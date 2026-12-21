package dev.logtide.sdk.ai;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientAsync;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JavaUsageTest extends AiTest {

    @Test
    void wrapsBothClientsAndCarriesTheConversation() {
        setAnswer((request, body) -> HarnessKt.json(OpenAIFixturesKt.completion("hi"), 200));
        OpenAIClient client = LogTideOpenAI.wrapOpenAI(OpenAIFixturesKt.openAI(getUrl(), 0));
        OpenAIClientAsync async = LogTideOpenAI.wrapOpenAI(
                OpenAIFixturesKt.openAI(getUrl(), 0).async(), new AiOptions(false, "from-option"));

        String id = LogTideAi.withConversation("java-1",
                () -> client.chat().completions().create(OpenAIFixturesKt.chat("hello")).idOrThrow());
        CompletableFuture<?> future;
        try (ConversationScope ignored = LogTideAi.openConversation("java-2")) {
            future = client.async().chat().completions().create(OpenAIFixturesKt.chat("hello"));
        }
        future.join();
        async.chat().completions().create(OpenAIFixturesKt.chat("hello")).join();
        LogTideAi.withConversation("java-3", () -> {
            try (AiCall call = LogTideAi.startAiCall(AiCallInfo.builder().provider("mistral").model("m").build())) {
                call.recordUsage(new AiUsage(3L, 1L));
            }
        });

        assertEquals("chatcmpl-1", id);
        assertEquals(
                java.util.List.of("java-1", "java-2", "from-option", "java-3"),
                spans(4).stream().map(s -> HarnessKt.string(s, "gen_ai.conversation.id")).toList());
    }
}
