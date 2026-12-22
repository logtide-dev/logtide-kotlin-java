package dev.logtide.sdk.ai;

import dev.logtide.sdk.otel.LogTideOpenTelemetry;

/** A program that exits with a stream still open: its span must reach the server. */
public final class ExitWithOpenStream {
    public static void main(String[] args) {
        LogTideOpenTelemetry.INSTANCE.create(args[1], "lp_test", null, "exit", null, null, 1.0);
        var client = LogTideOpenAI.wrapOpenAI(OpenAIFixturesKt.openAI(args[0], 0));
        var stream = client.chat().completions().createStreaming(OpenAIFixturesKt.chat("hello"));
        stream.stream().iterator().next();
        System.exit(0);
    }
}
