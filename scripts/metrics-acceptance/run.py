#!/usr/bin/env python3
"""接口监控验收:团队版 + Spring Boot 2 / Spring Boot 3 / Go(gin)示例服务,用 ab 压测,
比对团队版的统计和 ab 的结果(次数、错误数要完全一致,平均值和 P50 误差 <= 1%,
P95/P99 误差 <= 1% + 该耗时处一个直方图桶宽(见 docs/design/team-integration.md 3.2;400 ms 处约 1%)),
并检查关闭采集时不上报、团队版不可达时业务正常。

    python3 scripts/metrics-acceptance/run.py            # 在仓库根目录执行
    python3 scripts/metrics-acceptance/run.py --keep     # 跑完保留团队版,便于打开页面看

需要 JDK 17+、Maven、Go、ab(Apache Bench),Python 只用标准库。Maven 默认离线(-o),
本地仓库缺依赖时用 MAVEN_FLAGS="" 运行(会联网下载)。只访问 127.0.0.1,账号和令牌每次随机生成。
"""
import argparse
import csv
import http.cookiejar
import json
import os
import re
import secrets
import socket
import subprocess
import sys
import tempfile
import time
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
MAVEN_FLAGS = os.environ.get("MAVEN_FLAGS", "-o").split()
DEPENDENCY_PLUGIN = "org.apache.maven.plugins:maven-dependency-plugin:3.7.0"
TOLERANCE = 0.01


def bucket_width_ms(ms):
    """协议 3.2 的对数线性分桶在该耗时(毫秒)处的桶宽(毫秒)。"""
    v = int(ms * 1000)
    if v < 128:
        return 0.001
    return (1 << (v.bit_length() - 1 - 6)) / 1000


def tolerance(metric, ms):
    """平均值、P50 <= 1%;P95 / P99 是尾部,再放宽一个桶宽(直方图精度 + ab 在客户端计时的尾部差异)。"""
    return TOLERANCE + (bucket_width_ms(ms) / ms if metric in ("p95", "p99") else 0)
ROUNDS = 5
BATCH = 30000

procs = []


def run(cmd, cwd):
    r = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True)
    if r.returncode != 0:
        sys.exit(f"失败: {' '.join(cmd)}\n{r.stdout[-3000:]}\n{r.stderr[-3000:]}")
    return r.stdout


def mvn(cwd, *args):
    run(["mvn", "-q", *MAVEN_FLAGS, *args], cwd)


def build(work):
    print("构建团队版、Java 客户端、示例服务 ...", flush=True)
    mvn(ROOT / "csap-apidoc-team", "package", "-DskipTests")
    mvn(ROOT, "-pl", "csap-apidoc-team-client", "-am", "compile")
    apps = {}
    for name in ("boot2", "boot3"):
        cp_file = work / f"{name}.cp"
        mvn(HERE / "java" / name, f"{DEPENDENCY_PLUGIN}:build-classpath", f"-Dmdep.outputFile={cp_file}")
        cp = f"{ROOT / 'csap-apidoc-team-client' / 'target' / 'classes'}:{cp_file.read_text().strip()}"
        out = work / name
        out.mkdir()
        run(["javac", "-parameters", "-d", str(out), "-cp", cp, str(HERE / "java" / "src" / "LoadApp.java")], work)
        apps[name] = ["java", "-cp", f"{out}:{cp}", "acceptance.LoadApp"]
    go_bin = work / "metricsload"
    run(["go", "build", "-o", str(go_bin), "./internal/metricsload"], ROOT / "csap-apidoc-go")
    apps["go"] = [str(go_bin)]
    jars = [p for p in (ROOT / "csap-apidoc-team" / "server" / "target").glob("csap-apidoc-team-server-*.jar")]
    return jars[0], apps


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_port(port, proc, log, seconds=90):
    end = time.time() + seconds
    while time.time() < end:
        if proc.poll() is not None:
            break
        with socket.socket() as s:
            if s.connect_ex(("127.0.0.1", port)) == 0:
                return
        time.sleep(0.3)
    sys.exit(f"服务没启动起来,见 {log}")


def start(cmd, port, log, env=None):
    with open(log, "w") as f:
        p = subprocess.Popen(cmd, stdout=f, stderr=subprocess.STDOUT, env={**os.environ, **(env or {})}, cwd=log.parent)
    procs.append(p)
    wait_port(port, p, log)
    return p


def stop(p):
    p.terminate()
    try:
        p.wait(20)
    except subprocess.TimeoutExpired:
        p.kill()


class Team:
    def __init__(self, port):
        self.url = f"http://127.0.0.1:{port}"
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()),
                                                  urllib.request.ProxyHandler({}))

    def call(self, method, path, body=None):
        req = urllib.request.Request(self.url + path, method=method, data=None if body is None else json.dumps(body).encode(),
                                     headers={"Content-Type": "application/json", "X-CSAP-Team": "1"})
        with self.opener.open(req, timeout=10) as r:
            return json.loads(r.read() or b"null")

    def setup(self):
        self.password = "Aa1!" + secrets.token_urlsafe(12)
        self.call("POST", "/api/v1/setup", {"orgName": "验收", "username": "admin", "password": self.password, "displayName": "admin"})
        self.call("POST", "/api/v1/auth/login", {"username": "admin", "password": self.password})
        project = self.call("POST", "/api/v1/projects", {"name": "验收", "description": "", "requireApproval": False})["id"]
        return self.call("POST", "/api/v1/tokens", {"name": "accept", "scope": "REGISTER", "projectId": project})["token"]

    def endpoints(self, service):
        q = self.call("GET", f"/api/v1/metrics?service={service}&from={int((time.time() - 3600) * 1000)}&to={int((time.time() + 120) * 1000)}")
        return {f"{e['method']} {e['path']}": e for e in q["endpoints"]}


def start_app(name, cmd, team_url, token, metrics, work, label, service=None):
    service = service or f"accept-{name}"
    port = free_port()
    log = work / f"{label}.log"
    if name == "go":
        env = {"PORT": str(port), "CSAP_TEAM_URL": team_url, "CSAP_TEAM_TOKEN": token, "CSAP_TEAM_SERVICE": service, "METRICS": str(metrics).lower()}
        p = start(cmd, port, log, env)
    else:
        env = {"CSAP_APIDOC_TEAM_TOKEN": token}
        p = start(cmd + [f"--server.port={port}", "--server.address=127.0.0.1", "--csap.apidoc.team.enabled=true",
                         f"--csap.apidoc.team.url={team_url}", f"--csap.apidoc.team.service={service}",
                         f"--csap.apidoc.team.base-url=http://127.0.0.1:{port}",
                         f"--csap.apidoc.team.metrics.enabled={str(metrics).lower()}"], port, log, env)
    return p, f"http://127.0.0.1:{port}"


def ab(url, requests, concurrency, work, label):
    percentiles = work / f"{label}.csv"
    out = run(["ab", "-k", "-n", str(requests), "-c", str(concurrency), "-s", "30", "-e", str(percentiles), url], work)
    (work / f"{label}.ab").write_text(out)

    def num(pattern, default=None):
        m = re.search(pattern, out)
        return float(m.group(1)) if m else default

    with open(percentiles) as f:
        rows = {int(r[0]): float(r[1]) for r in list(csv.reader(f))[1:]}
    return {"count": int(num(r"Complete requests:\s+(\d+)")), "failed": int(num(r"Failed requests:\s+(\d+)")),
            "non2xx": int(num(r"Non-2xx responses:\s+(\d+)", 0)), "rps": num(r"Requests per second:\s+([\d.]+)"),
            # 连接耗时表里的平均值(四舍五入到毫秒);"Time per request" 把收尾时的空闲也算进去了,不能用
            "avg": num(r"Total:\s+\d+\s+(\d+)"), "p50": rows[50], "p95": rows[95], "p99": rows[99]}


ENDPOINTS = [  # 路径, 团队版里的路由, 请求数, 并发, 4xx, 5xx
    ("/accept/mix/1", "GET /accept/mix/{id}", 3000, 50, False, False),
    ("/accept/fail500", "GET /accept/fail500", 1000, 10, False, True),
    ("/accept/fail400", "GET /accept/fail400", 1000, 10, True, False),
]


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--keep", action="store_true", help="跑完不关团队版,按回车退出")
    args.add_argument("--work", help="日志和中间文件目录(默认临时目录)")
    opts = args.parse_args()
    work = Path(opts.work or tempfile.mkdtemp(prefix="csap-metrics-")).resolve()
    work.mkdir(parents=True, exist_ok=True)
    for name in ("boot2", "boot3"):
        if (work / name).exists():
            sys.exit(f"{work} 里有上次的产物,换一个空目录")
    failures = []

    def check(ok, what):
        if not ok:
            failures.append(what)

    jar, apps = build(work)
    team_port = free_port()
    start(["java", "-jar", str(jar), f"--server.port={team_port}", "--server.address=127.0.0.1",
           f"--spring.datasource.url=jdbc:h2:file:{work}/db;DB_CLOSE_ON_EXIT=FALSE"], team_port, work / "team.log")
    team = Team(team_port)
    token = team.setup()

    print("\n## 统计与 ab 对比(开启采集,混合接口并发 50,错误接口并发 10)\n")
    print("| 服务 | 接口 | 次数 ab / 团队版 | 4xx / 5xx | 平均 ms(误差) | P50 ms(误差) | P95 ms(误差) | P99 ms(误差) |")
    print("|---|---|---|---|---|---|---|---|", flush=True)
    gaps = []  # ab 比团队版多出的毫秒数
    for name, cmd in apps.items():
        app, url = start_app(name, cmd, team.url, token, True, work, f"{name}-on")
        ab(url + "/accept/fast", BATCH, 50, work, f"{name}-on-warm")  # 预热(另一个接口,不影响下面的比对)
        results = {route: ab(url + path, n, c, work, f"{name}-{route.split('/')[2]}") for path, route, n, c, _, _ in ENDPOINTS}
        deadline = time.time() + 100
        while True:  # 等到这一分钟结束、客户端发出
            got = team.endpoints(f"accept-{name}")
            if all(got.get(r, {}).get("count", 0) >= x["count"] for r, x in results.items()) or time.time() > deadline:
                break
            time.sleep(3)
        stop(app)
        for _, route, n, _, is4, is5 in ENDPOINTS:
            a, s = results[route], got.get(route)
            if s is None:
                check(False, f"{name} {route}: 团队版没有数据")
                continue
            check(a["failed"] == 0 and a["count"] == n == s["count"], f"{name} {route}: 次数 {a['count']} / {s['count']}")
            check(s["s4xx"] == (n if is4 else 0) and s["s5xx"] == (n if is5 else 0) and a["non2xx"] == s["s4xx"] + s["s5xx"],
                  f"{name} {route}: 错误数 ab {a['non2xx']},团队版 {s['s4xx']}/{s['s5xx']}")
            cells = []
            for mine, key in (("avg", "avgMs"), ("p50", "p50Ms"), ("p95", "p95Ms"), ("p99", "p99Ms")):
                diff = (s[key] - a[mine]) / a[mine]
                gaps.append(a[mine] - s[key])
                check(abs(diff) <= tolerance(mine, a[mine]), f"{name} {route}: {mine} ab {a[mine]} 团队版 {s[key]} ({diff:+.2%},容差 {tolerance(mine, a[mine]):.2%})")
                cells.append(f"{a[mine]:.1f} / {s[key]:.1f} ({diff:+.2%})")
            print(f"| {name} | `{route}` | {a['count']} / {s['count']} | {s['s4xx']} / {s['s5xx']} | " + " | ".join(cells) + " |", flush=True)

    if gaps:
        print(f"\nab 减团队版的绝对差:{min(gaps):+.1f} ~ {max(gaps):+.1f} ms。")
    print("\n## 开销与故障场景\n")
    print(f"空接口:三个实例同时起,轮流压 {ROUNDS} 轮(每轮 {BATCH} 次,并发 20),取中位数;混合接口 500 次,并发 50。\n")
    print("| 服务 | 场景 | 失败 / 非 2xx | 空接口 req/s 中位数(范围) | 空接口 P99 ms | 混合接口 P99 ms |")
    print("|---|---|---|---|---|---|", flush=True)
    for name, cmd in apps.items():
        def received():
            return team.endpoints(f"accept-{name}").get("GET /accept/fast", {}).get("count", 0)

        scenes = [("关闭采集", "off", team.url, False), ("开启采集", "on", team.url, True),
                  ("开启采集,团队版不可达", "down", f"http://127.0.0.1:{free_port()}", True)]
        base = received()
        # 关闭采集的实例用单独的服务名,团队版里这个服务应该一条数据都没有
        running = {key: start_app(name, cmd, url_of_team, token, metrics, work, f"{name}-{key}",
                                  None if metrics else f"accept-{name}-off")
                   for _, key, url_of_team, metrics in scenes}
        fast = {key: [] for key in running}
        for key, (_, url) in running.items():
            ab(url + "/accept/fast", BATCH, 20, work, f"{name}-{key}-warm")
        for i in range(ROUNDS):
            for key, (_, url) in running.items():
                fast[key].append(ab(url + "/accept/fast", BATCH, 20, work, f"{name}-{key}-fast{i}"))
        mix = {key: ab(url + "/accept/mix/1", 500, 50, work, f"{name}-{key}-mix") for key, (_, url) in running.items()}
        for key, (app, _) in running.items():
            stop(app)  # 关闭时补发当前分钟
        check(not team.endpoints(f"accept-{name}-off"), f"{name}: 关闭采集时团队版收到了数据")
        sent, expected = received() - base, (ROUNDS + 1) * BATCH
        check(sent == expected, f"{name}: 开启采集的实例应上报 {expected} 次,实际 {sent}")
        for scene, key, _, _ in scenes:
            bad = sum(x["failed"] + x["non2xx"] for x in fast[key]) + mix[key]["failed"] + mix[key]["non2xx"]
            check(bad == 0, f"{name} {scene}: 有 {bad} 个失败请求")
            rps = sorted(x["rps"] for x in fast[key])
            print(f"| {name} | {scene} | {bad} | {rps[ROUNDS // 2]:.0f} ({rps[0]:.0f}–{rps[-1]:.0f}) | "
                  f"{sorted(x['p99'] for x in fast[key])[ROUNDS // 2]:.1f} | {mix[key]['p99']:.0f} |", flush=True)

    print(f"\n日志和 ab 原始输出: {work}")
    if failures:
        print("\n未通过:\n- " + "\n- ".join(failures))
    else:
        print("\n全部通过。")
    if opts.keep:
        input(f"团队版 {team.url}(账号 admin,密码 {team.password}),按回车退出 ...")
    return 1 if failures else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    finally:
        for proc in procs:
            if proc.poll() is None:
                stop(proc)
