package dev.logtide.sdk.ai;

import dev.logtide.sdk.otel.LogTideOpenTelemetry;
import io.opentelemetry.sdk.trace.SdkTracerProvider;

/** Run in a class loader that has no provider client. */
public final class WithoutClients {
    public static boolean run() {
        LogTideOpenTelemetry.install(SdkTracerProvider.builder().build());
        try (AiCall call = LogTideAi.startAiCall(AiCallInfo.builder().model("m").captureContent(true).build())) {
            call.recordUsage(new AiUsage(1L, 2L));
        }
        return LogTideAi.withConversation("c", () -> true);
    }
}
