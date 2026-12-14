# CopilotKit BE

Spring Boot backend for the CopilotKit UI socket adapter.

## Stack

- Java 21
- Spring Boot 4.1.x
- Spring AI 2.0.x
- DeepSeek and OpenAI Chat Completions
- WebSocket endpoint: `/ws/copilot`

## Configuration

Choose the provider in `src/main/resources/application.yml` and restart the backend.
The relevant settings are shown below.

```yaml
spring:
  application:
    name: copilotkit-be
  ai:
    model:
      chat: deepseek # deepseek or openai
    deepseek:
      api-key: ""
      base-url: https://api.deepseek.com
      chat:
        model: deepseek-flash
    openai:
      api-key: ""
      base-url: https://api.openai.com/v1
      chat:
        model: gpt-5.4
```

Set the selected provider's API key in your local configuration. Keep real keys out of Git.
To use GPT, set `spring.ai.model.chat` to `openai`. To select a different GPT model, edit
`spring.ai.openai.chat.model`. The base URL should omit the trailing `/chat/completions`.

The same selection applies to Spring AI chat, tool tests, SSE and WebSocket streaming.
The existing `/api/deepseek/*` paths work with both providers for frontend compatibility.

## Debug logging

Enable Copilot debug logs in `src/main/resources/application.yml`:

```yaml
copilot:
  debug:
    enabled: true
```

When enabled, the backend logs:

- the raw WebSocket request payload from the UI;
- the parsed UI request used to build the LLM request;
- the final model request payload;
- raw and parsed tool call arguments returned by the LLM.

## Model smoke test

Before connecting the WebSocket flow, test the selected provider with:

```http
POST http://localhost:8080/api/deepseek/chat
Content-Type: application/json

{
  "message": "你好，简单介绍一下你自己"
}
```

Curl:

```bash
curl -X POST "http://localhost:8080/api/deepseek/chat" \
  -H "Content-Type: application/json; charset=utf-8" \
  --data-binary '{"message":"\u4f60\u597d\uff0c\u7b80\u5355\u4ecb\u7ecd\u4e00\u4e0b\u4f60\u81ea\u5df1"}'
```

## Tool call smoke test

This endpoint uses Spring AI `@Tool` declarations to send tool definitions to the selected model, disables automatic tool execution, and returns the model-requested tool calls.

```bash
curl -X POST "http://localhost:8080/api/deepseek/tool-call" \
  -H "Content-Type: application/json; charset=utf-8" \
  --data-binary '{"message":"\u5e2e\u6211\u52fe\u9009\u4eae\u70b9\u4ea7\u54c1"}'
```

## Streaming chat smoke test

### Optional local tool loop

The streaming service includes an opt-in `demo_calculate_sum(numbers)` tool. Enable it without editing `application.yml`:

```bash
mvn spring-boot:run "-Dspring-boot.run.arguments=--copilot.demo-tool.enabled=true"
```

It is off by default and is registered only when the request supplies no frontend UI tools. Ask the model to use `demo_calculate_sum` to add a few numbers. The backend executes the sum with BigDecimal, emits a `tool_result` with the original call ID and complete JSON (`tool`, `numbers`, `count`, `sum`), and passes the assistant tool call, reasoning (DeepSeek only) and matching tool result back to the model before the final streamed answer. There is one terminal `completed` per whole run and at most three model requests; invalid arguments, unsupported demo tools, premature stream closure and the request limit end with an error.

The existing frontend-tool path and independent tool-call test endpoint retain their original execution semantics. This is a small local demonstration, not an MCP executor. In `/extension-poc`, the optional “查看响应过程” action opens the independently recorded run after it finishes; earlier events remain inspectable even if intermediate messages are filtered from the chat.

This endpoint calls the Chat Completions streaming API of the selected provider directly so the server can split:

- `reasoning_content` -> `thinking_*`
- `content` -> `streaming_*`
- `tool_calls` -> `function_call`

It appends full messages to Redis per `threadId` and reads the latest ten messages for each model request.

```bash
curl -N -X POST "http://localhost:8080/api/deepseek/chat/stream" \
  -H "Content-Type: application/json; charset=utf-8" \
  --data-binary '{
    "threadId": "thread-demo-001",
    "message": "\u5e2e\u6211\u52fe\u9009\u4eae\u70b9\u4ea7\u54c1",
    "context": {
      "selectedChecklistItems": [],
      "selectedReleaseId": "release-001"
    },
    "tools": [
      {
        "name": "set_checklist_item",
        "description": "\u52fe\u9009\u6216\u53d6\u6d88\u52fe\u9009\u53d1\u5e03\u6e05\u5355\u91cc\u7684\u6307\u5b9a\u9879\u76ee",
        "parameters": {
          "type": "object",
          "properties": {
            "label": {
              "type": "string",
              "description": "\u6e05\u5355\u9879\u540d\u79f0"
            },
            "checked": {
              "type": "boolean",
              "description": "\u662f\u5426\u52fe\u9009"
            }
          },
          "required": ["label", "checked"]
        }
      }
    ]
  }'
```

## Frontend URL

The UI socket URL should point to:

```text
ws://localhost:8080/ws/copilot
```

The server emits the same frontend-facing protocol currently consumed by the UI adapter:

```json
{ "event": "streaming", "message": { "id": "msg-1", "content": "..." } }
```

Tool calls use:

```json
{
  "event": "function_call",
  "message": {
    "name": "set_checklist_item",
    "arguments": { "label": "亮点产品", "checked": true }
  }
}
```

## MCP Apps 工具

先在独立的 `mcp-component-server` 项目中运行 `npm run build` 和 `npm start`。启动 BE 时将 `COPILOT_MCP_URL` 设为 `http://127.0.0.1:3001/mcp`。未配置时聊天服务继续使用现有工具。

BE 在 SSE 和 WebSocket 聊天中发现 MCP 工具并在服务端执行。工具结果通过 `tool_result` 发送。内置工作区服务的工具关联了 UI 资源且执行成功时，还会发送一条自定义事件：

```json
{
  "isCompleted": false,
  "event": "mcp_app",
  "message": {
    "id": "call-1",
    "name": "get_server_time",
    "arguments": {
      "resourceUri": "ui://clock/index.html",
      "toolInput": {},
      "result": {
        "content": [{"type": "text", "text": "2026-11-08T09:00:00.000Z"}],
        "structuredContent": {"time": "2026-11-08T09:00:00.000Z"}
      }
    }
  }
}
```

App 的 HTML 由独立服务的 MCP `resources/read` 提供。

## 工作区目录与会话

运行前配置 `spring.data.redis`，使用现有 Spring Data Redis 与普通 Redis 实例。`copilot.redis.prefix` 默认值为 `copilotkit:v1`。测试和不同部署请分别设置独立前缀。会话和发布记录没有 TTL，Redis 的持久化、备份与逐出策略由部署者配置。模型历史保留原有消息结构，不需要向量索引。当前为单工作区 POC，尚无账号隔离。

前端通过同源 `/api/workspace` 使用这些操作。

| HTTP | 路径 | 用途 |
| --- | --- | --- |
| GET | `/catalog` | 插件清单、Skill 摘要、MCP 服务及发布工具 |
| POST | `/plugins`、`/skills`、`/mcp` | 新建传 revision 0，更新传当前版本，冲突返回 409 |
| GET | `/skills/{id}/versions/{revision}` | 取指定版本与全部文件，文件内容使用 Base64 |
| PUT / DELETE | `/{kind}/{id}` | 启停传 `{revision, enabled}`，删除带 `?revision=`。kind 为 plugins、skills 或 mcp |
| POST | `/mcp/test` | 传 `{url}` 测试连接并列出模型可见工具，不调用工具 |
| GET | `/mcp/{id}/tools?revision=…` | 查询当前服务仍可使用的发布工具 |
| GET / POST | `/sessions` | 列出或新建会话 |
| GET / PUT | `/sessions/{id}/messages` | 读取或按版本保存 UI 主历史 |
| GET | `/sessions/{id}` | 取会话信息 |
| PUT | `/sessions/{id}/title` | 更新标题 |

用户可在前端添加免认证的 Streamable HTTP 服务。默认支持公网 HTTPS 标准端口，后端启动时还可设置 `COPILOT_MCP_ALLOWED_URLS`，以英文逗号分隔允许连接的完整端点，例如 `http://127.0.0.1:3001/mcp,http://127.0.0.1:3002/mcp`。`copilot.mcp.url` 配置的工作区地址自动获准。请勿在地址中写入密钥、查询串或凭据。生产部署还需结合网络出口策略限制服务访问。

聊天请求中的 `parts` 使用 `pluginId`、`revision`、`commandId` 和 `refId` 确定命令。MCP 工具意图只携带 `args.toolName`，后端校验当前版本与工具范围。显式选择时仅 Agent A 可获得所选工具，Agent B 保留对比回答。只对受信的内置工作区服务发送可交互的 `mcp_app` 事件。旧的浏览器会话 Skill 登记接口已移除。
