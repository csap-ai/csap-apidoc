//! 示例:axum 项目接入 csap-apidoc(Rust 版,预览)。
//!
//! ```bash
//! cargo run -p axum-basic
//! curl http://localhost:8085/csap/apidoc
//! curl http://localhost:8085/api/v1/users/1001                  # 只返回规则放行的 id、name
//! curl -H 'Content-Type: application/json' -d '{"name":"a"}' http://localhost:8085/api/v1/users  # 校验拦截
//! ```

mod app;

use std::time::Duration;

use csap_apidoc_axum::watch;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let rules = std::env::var("CSAP_RULES_DIR")
        .unwrap_or_else(|_| concat!(env!("CARGO_MANIFEST_DIR"), "/rules").into());
    let (doc, app) = app::build(&rules);
    // 运行中修改规则文件自动生效
    watch(doc, Duration::from_secs(2));

    let addr = std::env::var("CSAP_ADDR").unwrap_or_else(|_| "127.0.0.1:8085".into());
    let listener = tokio::net::TcpListener::bind(&addr).await?;
    println!("文档: http://{addr}/csap/apidoc");
    axum::serve(listener, app).await?;
    Ok(())
}
