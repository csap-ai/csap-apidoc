#!/usr/bin/env python3
"""1.6.0 联调:真实的团队版 jar + PostgreSQL / MySQL(本地已有镜像)+ Go / Java / Rust 服务。

阶段:
  upgrade  团队版 1.1.0 jar 建库、注册服务,再换 1.6 jar 启动:schema 升级、审计链、数据都在(PG 和 MySQL 各一次)
  main     在 PG 多环境(dev / test)上:T1 发布记录与 docs.breaking、T2 权限过滤(文档/搜索/规则/监控)、
           T4 监控数字与告警、Java context-path 下敏感接口匹配、Rust 服务进文档中心
只访问 127.0.0.1;账号、密码、令牌每次随机生成。需要本地已有 postgres:16-alpine、mysql:8.0 镜像。

准备(在仓库根目录):
  # 团队版前端一定要先构建,jar 只会打包已有的 web/dist
  (cd csap-apidoc-team/web && npm ci && npm run build) && (cd csap-apidoc-team && mvn -B package -DskipTests)
  # 1.1.0 的 jar:git worktree add --detach /tmp/team-v110 csap-apidoc-team/v1.1.0,在其 csap-apidoc-team 下同样 package
  (cd scripts/it-1.6/goapp && cp ../../../csap-apidoc-go/go.sum . && go build -o it16app .)
  (cd csap-apidoc-rust && cargo build --release -p axum-basic)            # 可选
  # Java 示例(可选):example/example-spring-boot3 的 fat jar,依赖要是当前代码构建的(含 team-client 监控)

运行:
  IT_ROOT=$PWD IT_WORK=/tmp/it16 IT_JAR_OLD=<1.1.0 jar> IT_JAR_NEW=<当前 jar> IT_GOAPP=scripts/it-1.6/goapp/it16app \
  IT_JAVA_APP=<可选> IT_RUST_APP=csap-apidoc-rust/target/release/axum-basic python3 scripts/it-1.6/run.py
  IT_PHASES=main 只跑多环境阶段;IT_KEEP=1 跑完保留环境(删除 $IT_WORK/keep.flag 退出),便于打开页面看。
"""
import http.cookiejar
import http.server
import json
import os
import secrets
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(os.environ["IT_ROOT"])
WORK = Path(os.environ["IT_WORK"])
WORK.mkdir(parents=True, exist_ok=True)
JAR_OLD = os.environ["IT_JAR_OLD"]
JAR_NEW = os.environ["IT_JAR_NEW"]
GOAPP = os.environ["IT_GOAPP"]
JAVA_APP = os.environ.get("IT_JAVA_APP", "")
RUST_APP = os.environ.get("IT_RUST_APP", "")
PHASES = os.environ.get("IT_PHASES", "upgrade,main").split(",")
PG_PASSWORD = "pg" + secrets.token_hex(8)
procs, containers, failures, notes = [], [], [], []


def log(*a):
    print(*a, flush=True)


def check(ok, what):
    log(("  ok   " if ok else "  FAIL ") + what)
    if not ok:
        failures.append(what)
    return ok


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_port(port, proc=None, seconds=120, what=""):
    end = time.time() + seconds
    while time.time() < end:
        if proc is not None and proc.poll() is not None:
            raise SystemExit(f"{what} 进程退出了")
        with socket.socket() as s:
            if s.connect_ex(("127.0.0.1", port)) == 0:
                return
        time.sleep(0.5)
    raise SystemExit(f"{what} 端口 {port} 没起来")


def start(cmd, port, name, env=None, cwd=None):
    logf = open(WORK / f"{name}.log", "a")
    p = subprocess.Popen(cmd, stdout=logf, stderr=subprocess.STDOUT, env={**os.environ, **(env or {})}, cwd=cwd or WORK)
    procs.append(p)
    wait_port(port, p, what=name)
    return p


def stop(p):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(30)
        except subprocess.TimeoutExpired:
            p.kill()


def sh(*cmd):
    return subprocess.run(cmd, check=True, capture_output=True, text=True).stdout


def until(fn, seconds, what, step=2):
    end = time.time() + seconds
    last = None
    while time.time() < end:
        try:
            last = fn()
            if last:
                return last
        except Exception as e:  # noqa
            last = e
        time.sleep(step)
    check(False, f"{what}(等了 {seconds}s,最后一次:{str(last)[:200]})")
    return None


# ---------------------------------------------------------------- 数据库容器
def pg():
    port = free_port()
    name = f"it16-pg-{secrets.token_hex(3)}"
    sh("docker", "run", "-d", "--rm", "--name", name, "-p", f"127.0.0.1:{port}:5432",
       "-e", "POSTGRES_DB=app_team", "-e", "POSTGRES_USER=csap", "-e", f"POSTGRES_PASSWORD={PG_PASSWORD}",
       "-v", f"{ROOT}/csap-apidoc-team/docker/multi-env-init.sql:/docker-entrypoint-initdb.d/10-multi-env.sql:ro",
       "postgres:16-alpine")
    containers.append(name)
    until(lambda: subprocess.run(["docker", "exec", name, "pg_isready", "-U", "csap", "-d", "app_team"],
                                 capture_output=True).returncode == 0 and
          subprocess.run(["docker", "exec", name, "psql", "-U", "csap", "-d", "app_test", "-c", "select 1"],
                         capture_output=True).returncode == 0, 90, "PostgreSQL 就绪", 1)
    time.sleep(2)
    base = f"jdbc:postgresql://127.0.0.1:{port}"
    return {"main": f"{base}/app_team", "dev": f"{base}/app_dev", "test": f"{base}/app_test", "user": "csap", "name": name}


def mysql():
    port = free_port()
    name = f"it16-my-{secrets.token_hex(3)}"
    sh("docker", "run", "-d", "--rm", "--name", name, "-p", f"127.0.0.1:{port}:3306",
       "-e", f"MYSQL_ROOT_PASSWORD={PG_PASSWORD}", "-e", "MYSQL_DATABASE=app_team", "-e", "MYSQL_USER=csap",
       "-e", f"MYSQL_PASSWORD={PG_PASSWORD}", "mysql:8.0")
    containers.append(name)
    until(lambda: subprocess.run(["docker", "exec", name, "mysql", "-ucsap", f"-p{PG_PASSWORD}", "-e", "select 1", "app_team"],
                                 capture_output=True).returncode == 0, 180, "MySQL 就绪", 2)
    return {"main": f"jdbc:mysql://127.0.0.1:{port}/app_team?useSSL=false&allowPublicKeyRetrieval=true", "user": "csap", "name": name}


# ---------------------------------------------------------------- 团队版
class Api:
    def __init__(self, url):
        self.url = url
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
                                                  urllib.request.ProxyHandler({}))

    def req(self, method, path, body=None, bearer=None):
        h = {"Content-Type": "application/json", "X-CSAP-Team": "1"}
        if bearer:
            h["Authorization"] = "Bearer " + bearer
        r = urllib.request.Request(self.url + path, method=method, headers=h,
                                   data=None if body is None else json.dumps(body).encode())
        try:
            with self.opener.open(r, timeout=20) as resp:
                raw = resp.read()
                return resp.status, (json.loads(raw) if raw and raw[:1] in b"[{" else raw.decode(errors="replace"))
        except urllib.error.HTTPError as e:
            raw = e.read()
            try:
                return e.code, json.loads(raw)
            except Exception:  # noqa
                return e.code, raw.decode(errors="replace")

    def ok(self, method, path, body=None):
        s, b = self.req(method, path, body)
        if s != 200:
            raise RuntimeError(f"{method} {path} -> {s} {str(b)[:300]}")
        return b

    def login(self, user, pwd):
        return self.ok("POST", "/api/v1/auth/login", {"username": user, "password": pwd})


def team(jar, db, name, envs=True, extra=()):
    port = free_port()
    args = ["java", "-jar", jar, f"--server.port={port}", "--server.address=127.0.0.1",
            f"--spring.datasource.url={db['main']}", f"--spring.datasource.username={db['user']}",
            f"--spring.datasource.password={PG_PASSWORD}", "--csap.team.docs.refresh-seconds=5",
            f"--csap.team.public-url=http://127.0.0.1:{port}"]
    # 1.1.0 用 CSAP_TEAM_DB_* 也行,这里统一走 spring.datasource
    if envs and "dev" in db:
        for i, k in enumerate(("dev", "test")):
            args += [f"--csap.team.environments[{i}].key={k}", f"--csap.team.environments[{i}].name={k}",
                     f"--csap.team.environments[{i}].datasource.url={db[k]}",
                     f"--csap.team.environments[{i}].datasource.username={db['user']}",
                     f"--csap.team.environments[{i}].datasource.password={PG_PASSWORD}"]
    p = start(args + list(extra), port, name)
    return p, Api(f"http://127.0.0.1:{port}")


def go_service(api, token, service, version="1"):
    port = free_port()
    p = start([GOAPP], port, f"go-{service}-v{version}",
              {"PORT": str(port), "CSAP_TEAM_URL": api.url, "CSAP_TEAM_TOKEN": token, "SERVICE": service, "VERSION": version})
    return p, f"http://127.0.0.1:{port}"


def hit(url, n):
    codes = {}
    for _ in range(n):
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(url, timeout=10) as r:
                codes[r.status] = codes.get(r.status, 0) + 1
        except urllib.error.HTTPError as e:
            codes[e.code] = codes.get(e.code, 0) + 1
    return codes


# ---------------------------------------------------------------- Webhook 接收
class Hooks(http.server.BaseHTTPRequestHandler):
    got = []

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        try:
            Hooks.got.append(json.loads(body))
        except Exception:  # noqa
            Hooks.got.append({"raw": body.decode(errors="replace")})
        self.send_response(200)
        self.end_headers()

    def log_message(self, *a):
        pass


def hook_server():
    port = free_port()
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", port), Hooks)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return f"http://127.0.0.1:{port}/hook"


# ---------------------------------------------------------------- 阶段 1:升级
def upgrade(dbkind):
    log(f"\n## 升级 1.1.0 -> 1.6({dbkind})")
    db = pg() if dbkind == "pg" else mysql()
    old, api = team(JAR_OLD, db, f"team-old-{dbkind}")
    pwd = "Aa1!" + secrets.token_urlsafe(12)
    api.ok("POST", "/api/v1/setup", {"orgName": "联调", "username": "admin", "password": pwd, "displayName": "admin"})
    api.login("admin", pwd)
    project = api.ok("POST", "/api/v1/projects", {"name": "订单", "description": "", "requireApproval": False})["id"]
    tok = api.ok("POST", "/api/v1/tokens", {"name": "dev", "scope": "REGISTER", "projectId": project})["token"]
    g, _ = go_service(api, tok, "up-order")
    until(lambda: any(s.get("service") == "up-order" for s in api.ok("GET", "/api/v1/services")), 30, "1.1.0 收到 1.6 Go 客户端注册")
    time.sleep(8)
    s, docs = api.req("GET", "/api/v1/docs/up-order")
    check(s == 200 and "apiList" in json.dumps(docs), "1.1.0 能拉到 1.6 Go 服务的文档")
    audit_before = api.ok("GET", "/api/v1/audit?page=1&size=100")
    stop(g)
    gl = (WORK / "go-up-order-v1.log").read_text()
    check("panic" not in gl, "1.6 Go 客户端对 1.1.0 团队版上报监控不 panic(1.1.0 没有监控接口)")
    stop(old)
    new, api = team(JAR_NEW, db, f"team-new-{dbkind}")
    api.login("admin", pwd)
    check(any(s.get("service") == "up-order" for s in api.ok("GET", "/api/v1/services")), "升级后服务还在")
    v = api.ok("GET", "/api/v1/audit/verify")
    check(v.get("ok") is True, f"升级后审计链校验通过:{str(v)[:200]}")
    audit_after = api.ok("GET", "/api/v1/audit?page=1&size=100")
    check(audit_after.get("total", 0) >= audit_before.get("total", 0), "升级后审计记录没丢")
    tl = (WORK / f"team-new-{dbkind}.log").read_text()
    check("ERROR" not in tl.split("Started")[0], "1.6 启动日志(升级过程)无 ERROR")
    for path in ("/api/v1/releases", "/api/v1/metrics", "/api/v1/metrics/rules", "/api/v1/auth/methods"):
        s, _ = api.req("GET", path)
        check(s == 200, f"升级后 {path} 可用({s})")
    stop(new)
    sh("docker", "rm", "-f", db["name"])
    containers.remove(db["name"])


# ---------------------------------------------------------------- 阶段 2:多环境 + 新功能
def main_flow():
    log("\n## 多环境联调(PostgreSQL,dev / test)")
    db = pg()
    hook = hook_server()
    tp, admin = team(JAR_NEW, db, "team-main")
    pwd = "Aa1!" + secrets.token_urlsafe(12)
    admin.ok("POST", "/api/v1/setup", {"orgName": "联调", "username": "admin", "password": pwd, "displayName": "admin"})
    admin.login("admin", pwd)
    project = admin.ok("POST", "/api/v1/projects", {"name": "订单", "description": "", "requireApproval": False})["id"]
    tok_dev = admin.ok("POST", "/api/v1/tokens", {"name": "dev", "scope": "REGISTER", "projectId": project, "env": "dev"})["token"]
    tok_test = admin.ok("POST", "/api/v1/tokens", {"name": "test", "scope": "REGISTER", "projectId": project, "env": "test"})["token"]
    admin.ok("POST", "/api/v1/webhooks", {"projectId": project, "name": "联调", "kind": "GENERIC", "url": hook,
                                          "events": ["docs.breaking", "metrics.alert"]})
    users = {}
    for name, role in (("viewer1", "VIEWER"), ("dev1", "DEVELOPER"), ("maint1", "MAINTAINER")):
        up = "Aa1!" + secrets.token_urlsafe(12)
        u = admin.ok("POST", "/api/v1/users", {"username": name, "displayName": name, "password": up, "orgRole": "MEMBER"})
        admin.ok("PUT", f"/api/v1/projects/{project}/members/{u['id']}", {"role": role})
        a = Api(admin.url)
        a.login(name, up)
        users[name] = (u["id"], a)

    order_dev, order_url = go_service(admin, tok_dev, "it-order")
    user_dev, user_url = go_service(admin, tok_dev, "it-user")
    order_test, _ = go_service(admin, tok_test, "it-order")

    def svc_envs():
        return {(s["service"], s.get("env")) for s in admin.ok("GET", "/api/v1/services")}
    until(lambda: {("it-order", "dev"), ("it-user", "dev"), ("it-order", "test")} <= svc_envs() or
          len([s for s in admin.ok("GET", "/api/v1/services") if s["service"] in ("it-order", "it-user")]) >= 2,
          40, "三个实例注册(dev 两个服务、test 一个)")
    log("  services:", json.dumps(admin.ok("GET", "/api/v1/services"), ensure_ascii=False)[:600])

    def doc_methods(api, svc, env="dev"):
        s, d = api.req("GET", f"/api/v1/docs/{svc}?env={env}")
        if s != 200:
            return s, set()
        keys = set()
        if isinstance(d, dict) and isinstance(d.get("data"), dict):
            d = d["data"]
        for c in (d.get("apiList") or []):
            for m in (c.get("methodList") or []):
                keys.add(m.get("key") or m.get("name"))
        return s, keys
    until(lambda: len(doc_methods(admin, "it-order")[1]) >= 4, 40, "dev 的 it-order 文档拉到 4 个接口")
    until(lambda: len(doc_methods(admin, "it-order", "test")[1]) >= 4, 40, "test 的 it-order 文档拉到")

    # ---- T2 权限
    log("\n### T2 细粒度权限")
    secret_key = next(k for k in doc_methods(admin, "it-order")[1] if k and k.endswith("secret"))
    admin.ok("PUT", f"/api/v1/services/it-order/permissions/api", {"apiKey": secret_key, "minRole": "DEVELOPER", "rulesLocked": True})
    viewer_id, viewer = users["viewer1"]
    admin.ok("PUT", f"/api/v1/services/it-user/permissions/members/{viewer_id}", {"role": "NONE"})
    vs = {s["service"] for s in viewer.ok("GET", "/api/v1/services")}
    check("it-order" in vs and "it-user" not in vs, f"VIEWER 被设为不可见后看不到 it-user:{vs}")
    s, _ = viewer.req("GET", "/api/v1/docs/it-user?env=dev")
    check(s in (403, 404), f"VIEWER 直接拉 it-user 文档被拒({s})")
    _, vkeys = doc_methods(viewer, "it-order")
    check(secret_key not in vkeys and len(vkeys) >= 3, f"VIEWER 的文档里没有敏感接口:{sorted(vkeys)}")
    _, dkeys = doc_methods(users["dev1"][1], "it-order")
    check(secret_key in dkeys, "DEVELOPER 能看到敏感接口")
    sr = viewer.ok("GET", "/api/v1/docs/search?q=" + urllib.parse.quote("敏感"))
    check("secret" not in json.dumps(sr), "VIEWER 搜索'敏感'搜不到")
    sr = viewer.ok("GET", "/api/v1/docs/search?q=" + urllib.parse.quote("订单"))
    check("it-user" not in json.dumps(sr), "VIEWER 搜索结果里没有不可见服务")
    sr = users["dev1"][1].ok("GET", "/api/v1/docs/search?q=" + urllib.parse.quote("敏感"))
    check("secret" in json.dumps(sr), "DEVELOPER 能搜到敏感接口")

    # ---- T4 监控(含敏感接口过滤)
    log("\n### T4 接口监控")
    admin.ok("POST", "/api/v1/metrics/rules", {"name": "出错率", "projectId": project, "service": "it-order", "env": "dev",
                                              "metric": "ERROR_RATE", "threshold": 10, "windowMinutes": 1, "minRequests": 5, "enabled": True})
    sent = {"GET /api/orders/{id}": hit(order_url + "/api/orders/7", 40),
            "GET /api/orders/secret/{id}": hit(order_url + "/api/orders/secret/1", 15),
            "GET /api/orders/boom": hit(order_url + "/api/orders/boom", 25)}
    hit(user_url + "/api/orders/1", 10)
    log("  sent:", sent)
    # Gin 的路由模板写作 :id,团队版统一成 {id}
    t0 = time.time()

    def metrics(api, q="env=dev"):
        return api.ok("GET", f"/api/v1/metrics?{q}&from={int((t0 - 600) * 1000)}&to={int((time.time() + 120) * 1000)}")

    def ep_map(m):
        return {(e["service"], f"{e['method']} {e['path']}"): e for e in m["endpoints"]}
    got = until(lambda: (lambda m: m if sum(e["count"] for e in m["endpoints"]) >= 90 else None)(metrics(admin)), 150,
                "监控数据在一分钟内上报到团队版", 5)
    if got:
        em = ep_map(got)
        for route, codes in sent.items():
            e = em.get(("it-order", route))
            n = sum(codes.values())
            check(e is not None and e["count"] == n, f"{route} 次数 {n} / {e and e['count']}")
        boom = em.get(("it-order", "GET /api/orders/boom"))
        check(boom is not None and boom["s5xx"] == 25, f"boom 5xx 25 / {boom and boom['s5xx']}")
        vm = ep_map(metrics(viewer))
        check(not any(k[0] == "it-user" for k in vm), "VIEWER 的监控里没有不可见服务")
        check(("it-order", "GET /api/orders/secret/{id}") not in vm and ("it-order", "GET /api/orders/{id}") in vm,
              f"VIEWER 的监控里没有敏感接口:{sorted(vm)}")
        dm = ep_map(metrics(users["dev1"][1]))
        check(("it-order", "GET /api/orders/secret/{id}") in dm, "DEVELOPER 的监控里有敏感接口")
    # 告警:窗口截止到上一分钟之前,最多等 3 分钟
    alert = until(lambda: [h for h in Hooks.got if h.get("event") == "metrics.alert"], 200, "出错率告警 Webhook(metrics.alert)", 5)
    if alert:
        a = alert[0]
        check(a.get("alert", {}).get("state") == "firing" and "boom" in json.dumps(a), f"告警内容:{json.dumps(a, ensure_ascii=False)[:300]}")
        check("secret" not in json.dumps(a), "告警里不带敏感接口")
    al = admin.ok("GET", "/api/v1/metrics/alerts")
    check("boom" in json.dumps(al), "控制台正在告警列表里有 boom")

    # ---- T1 发布记录(dev 的 it-order 升到 v2:删接口、删返回字段)
    log("\n### T1 破坏性变更告警")
    stop(order_dev)
    order_dev, order_url = go_service(admin, tok_dev, "it-order", "2")
    rel = until(lambda: (lambda r: r if r.get("total", 0) >= 1 else None)(
        admin.ok("GET", f"/api/v1/releases?projectId={project}&service=it-order&env=dev&level=breaking")), 90,
        "dev 的 it-order 出现 BREAKING 发布记录", 3)
    if rel:
        d = admin.ok("GET", f"/api/v1/releases/{rel['items'][0]['id']}")
        txt = json.dumps(d, ensure_ascii=False)
        check("create" in txt and "phone" in txt, f"记录里有删除接口和删除字段:{txt[:400]}")
    t = admin.ok("GET", f"/api/v1/releases?projectId={project}&service=it-order&env=test")
    check(t.get("total", 0) == 0, "test 环境没有发布记录(只改了 dev)")
    bh = until(lambda: [h for h in Hooks.got if h.get("event") == "docs.breaking"], 30, "docs.breaking Webhook")
    if bh:
        check("it-order" in json.dumps(bh[0]), "docs.breaking 里是 it-order")
    vr = viewer.ok("GET", f"/api/v1/releases?projectId={project}")
    check("secret" not in json.dumps(vr), "VIEWER 的发布记录里不带敏感接口")
    s, _ = viewer.req("GET", "/api/v1/releases?service=it-user")
    vr2 = viewer.ok("GET", f"/api/v1/releases?projectId={project}")
    check("it-user" not in json.dumps(vr2), "VIEWER 的发布记录里没有不可见服务")

    # ---- Java:context-path 下的监控与敏感接口
    if JAVA_APP:
        log("\n### Java 服务(context-path=/ctx)")
        jport = free_port()
        jp = start(["java", "-jar", JAVA_APP, f"--server.port={jport}", "--server.address=127.0.0.1",
                    "--server.servlet.context-path=/ctx", "--csap.apidoc.team.enabled=true", f"--csap.apidoc.team.url={admin.url}",
                    "--csap.apidoc.team.service=it-java", f"--csap.apidoc.team.base-url=http://127.0.0.1:{jport}/ctx",
                    "--csap.apidoc.team.metrics.enabled=true"], jport, "java-app", {"CSAP_APIDOC_TEAM_TOKEN": tok_dev})
        until(lambda: len(doc_methods(admin, "it-java")[1]) > 0, 90, "it-java 注册并拉到文档")
        s, d = admin.req("GET", "/api/v1/docs/it-java?env=dev")
        d = d.get("data", d)
        ms = [m for c in (d.get("apiList") or []) for m in (c.get("methodList") or [])]
        target = None
        for m in ms:
            if "GET" not in (m.get("methods") or []):
                continue
            for base in (m.get("apiPath") or [""]):
                for sub in (m.get("paths") or [""]):
                    p = (base.rstrip("/") + "/" + sub.lstrip("/")).rstrip("/") if sub else base
                    if p and "{" not in p:
                        target = (m, p)
                        break
                if target:
                    break
            if target:
                break
        if check(target is not None, "Java 文档里找到一个无路径变量的 GET 接口"):
            m, p = target
            log("  java 接口:", m.get("key"), p)
            admin.ok("PUT", "/api/v1/services/it-java/permissions/api", {"apiKey": m["key"], "minRole": "DEVELOPER", "rulesLocked": False})
            codes = hit(f"http://127.0.0.1:{jport}/ctx{p}", 12)
            log("  java hit:", codes)
            jm = until(lambda: (lambda m2: m2 if any(e["service"] == "it-java" for e in m2["endpoints"]) else None)(
                metrics(admin)), 150, "it-java 的监控数据上报", 5)
            if jm:
                je = [e for e in jm["endpoints"] if e["service"] == "it-java"]
                log("  java 监控里的路径:", [(e["method"], e["path"], e["count"]) for e in je])
                notes.append(f"Java context-path:文档路径 {p},监控路径 {[e['path'] for e in je]}")
                vj = [e for e in metrics(viewer)["endpoints"] if e["service"] == "it-java"]
                check(not any(e["count"] == sum(codes.values()) and e["path"].endswith(p) for e in vj),
                      f"context-path 下 VIEWER 的监控里没有敏感接口:{[(e['path'], e['count']) for e in vj]}")
        stop(jp)

    # ---- Rust:手工登记,进文档中心
    if RUST_APP:
        log("\n### Rust 服务(axum-basic,手工登记)")
        rport = free_port()
        rp = start([RUST_APP], rport, "rust-app", {"CSAP_ADDR": f"127.0.0.1:{rport}",
                                                  "CSAP_RULES_DIR": str(ROOT / "csap-apidoc-rust/examples/axum-basic/rules")},
                   cwd=ROOT / "csap-apidoc-rust/examples/axum-basic")
        admin.ok("POST", "/api/v1/services", {"service": "it-rust", "baseUrl": f"http://127.0.0.1:{rport}", "projectId": project, "env": "dev"})
        until(lambda: len(doc_methods(admin, "it-rust")[1]) > 0, 40, "团队版文档中心拉到 Rust 服务文档")
        log("  rust 接口:", sorted(doc_methods(admin, "it-rust")[1]))
        stop(rp)

    log("\n团队版:", admin.url, " 管理员 admin(密码见", WORK / "admin.txt", ")")
    (WORK / "admin.txt").write_text(pwd)
    if os.environ.get("IT_KEEP"):
        (WORK / "keep.flag").write_text(admin.url)
        log("IT_KEEP:保留环境,删除", WORK / "keep.flag", "后退出")
        while (WORK / "keep.flag").exists():
            time.sleep(2)


if __name__ == "__main__":
    try:
        if "upgrade" in PHASES:
            upgrade("pg")
            upgrade("mysql")
        if "main" in PHASES:
            main_flow()
    except SystemExit as e:
        failures.append(f"中止:{e}")
    except Exception as e:  # noqa
        import traceback
        traceback.print_exc()
        failures.append(f"异常:{e}")
    finally:
        for p in reversed(procs):
            stop(p)
        for c in containers:
            subprocess.run(["docker", "rm", "-f", c], capture_output=True)
    log("\n说明:\n- " + "\n- ".join(notes) if notes else "")
    log("\n未通过:\n- " + "\n- ".join(failures) if failures else "\n全部通过。")
    sys.exit(1 if failures else 0)
