package dev.logtide.sdk.ai

import com.openai.client.OpenAIClient
import com.openai.client.okhttp.OpenAIOkHttpClient
import com.openai.models.ChatModel
import com.openai.models.chat.completions.ChatCompletionCreateParams

fun openAI(url: String, retries: Int = 0): OpenAIClient =
    OpenAIOkHttpClient.builder().baseUrl("$url/v1").apiKey("test").maxRetries(retries).build()

fun chat(prompt: String = "hello"): ChatCompletionCreateParams =
    ChatCompletionCreateParams.builder().model(ChatModel.of("gpt-test")).addUserMessage(prompt).build()

fun completion(content: String = "hi there") = """
{"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"gpt-test-2026",
 "choices":[{"index":0,"finish_reason":"stop","logprobs":null,
   "message":{"role":"assistant","content":"$content","refusal":null}}],
 "usage":{"prompt_tokens":100,"completion_tokens":7,"total_tokens":107,
   "prompt_tokens_details":{"cached_tokens":60}}}
""".trimIndent()

fun toolCallCompletion(arguments: String = """{\"city\":\"Rome\"}""") = """
{"id":"chatcmpl-2","object":"chat.completion","created":1,"model":"gpt-test-2026",
 "choices":[{"index":0,"finish_reason":"tool_calls","logprobs":null,
   "message":{"role":"assistant","content":null,"refusal":null,
     "tool_calls":[{"id":"call_1","type":"function","function":{"name":"Weather","arguments":"$arguments"}}]}}],
 "usage":{"prompt_tokens":20,"completion_tokens":5,"total_tokens":25}}
""".trimIndent()

private fun chunk(choices: String, usage: String = "null") =
    """data: {"id":"chatcmpl-3","object":"chat.completion.chunk","created":1,"model":"gpt-test-2026","choices":$choices,"usage":$usage}""" + "\n\n"

fun textChunk(text: String) = chunk("""[{"index":0,"delta":{"content":"$text"},"finish_reason":null}]""")

val lastChunks = chunk("""[{"index":0,"delta":{},"finish_reason":"stop"}]""") +
    chunk("[]", """{"prompt_tokens":9,"completion_tokens":2,"total_tokens":11}""") + "data: [DONE]\n\n"

val chatStream = chunk("""[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]""") +
    textChunk("Hel") + textChunk("lo") + lastChunks

fun apiError(message: String) =
    """{"error":{"message":"$message","type":"invalid_request_error","code":"bad_thing","param":null}}"""
