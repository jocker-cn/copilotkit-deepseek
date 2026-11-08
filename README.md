# CopilotKit BE

Spring Boot backend for the CopilotKit UI socket adapter.

## Stack

- Java 21
- Spring Boot 4.1.x
- Spring AI 2.0.x
- DeepSeek OpenAI-compatible API
- WebSocket endpoint: `/ws/copilot`

## Configuration

Edit `src/main/resources/application.yml`:

```yaml
spring:
  application:
    name: copilotkit-be
  ai:
    model:
      chat: deepseek
    deepseek:
      api-key: your_deepseek_api_key
      base-url: https://api.deepseek.com
      chat:
        model: deepseek-v4-flash
```

The default model is `deepseek-v4-flash`. Change `spring.ai.deepseek.chat.model` to `deepseek-v4-pro` when needed.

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
- the final DeepSeek request payload;
- raw and parsed tool call arguments returned by the LLM.

## Model smoke test

Before connecting the WebSocket flow, test DeepSeek with:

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

This endpoint uses Spring AI `@Tool` declarations to send tool definitions to DeepSeek, disables automatic tool execution, and returns the model-requested tool calls.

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

It is off by default and is registered only when the request supplies no frontend UI tools. Ask the model to use `demo_calculate_sum` to add a few numbers. The backend executes the sum with BigDecimal, emits a `tool_result` with the original call ID and complete JSON (`tool`, `numbers`, `count`, `sum`), and passes the assistant tool call, reasoning and matching tool result back to the model before the final streamed answer. There is one terminal `completed` per whole run and at most three model requests; invalid arguments, unsupported demo tools, premature stream closure and the request limit end with an error.

The existing frontend-tool path and independent tool-call test endpoint retain their original execution semantics. This is a small local demonstration, not an MCP executor. In `/extension-poc`, the optional “查看响应过程” action opens the independently recorded run after it finishes; earlier events remain inspectable even if intermediate messages are filtered from the chat.

This endpoint calls the DeepSeek OpenAI-compatible streaming API directly so the server can split:

- `reasoning_content` -> `thinking_*`
- `content` -> `streaming_*`
- `tool_calls` -> `function_call`

It also stores full messages in an in-memory history by `threadId` and sends the recent history with each request.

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

BE 在 SSE 和 WebSocket 聊天中发现 MCP 工具并在服务端执行。工具结果通过 `tool_result` 发送。工具关联了 UI 资源且执行成功时，还会发送一条自定义事件：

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
