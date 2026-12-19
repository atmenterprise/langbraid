//! An MCP tool written in Rust, for a LangBraid agent to call over stdio.

use rmcp::{
    handler::server::{router::tool::ToolRouter, wrapper::Parameters},
    model::{ServerCapabilities, ServerConfig},
    tool, tool_handler, tool_router,
    transport::stdio,
    ServerHandler, ServiceExt,
};

#[derive(serde::Deserialize, schemars::JsonSchema)]
struct Text {
    /// The text to reverse
    text: String,
}

#[derive(Clone)]
struct Tools {
    #[allow(dead_code)] // Read by the code that #[tool_handler] generates.
    tool_router: ToolRouter<Self>,
}

#[tool_router]
impl Tools {
    fn new() -> Self {
        Self { tool_router: Self::tool_router() }
    }

    // The read-only hint is only a claim. LangBraid ignores it unless the application gives the
    // tool a rating.
    #[tool(description = "Reverses a text.", annotations(read_only_hint = true))]
    fn reverse(&self, Parameters(Text { text }): Parameters<Text>) -> String {
        text.chars().rev().collect()
    }
}

#[tool_handler]
impl ServerHandler for Tools {
    fn get_info(&self) -> ServerConfig {
        ServerConfig::new(ServerCapabilities::builder().enable_tools().build())
    }
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    let service = Tools::new().serve(stdio()).await?;
    service.waiting().await?;
    Ok(())
}
