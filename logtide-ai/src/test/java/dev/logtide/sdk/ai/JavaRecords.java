package dev.logtide.sdk.ai;

/** A Java record, as a tool of a Java application would use. */
public final class JavaRecords {
    public record Shot(String imageUrl, String data) {}

    public static Shot shot() {
        return new Shot("https://files.example/LINK", "QUJD".repeat(200));
    }
}
