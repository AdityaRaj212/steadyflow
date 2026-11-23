package dev.adityaraj.steadyflow.chaos.harness;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Where scenario reports and container logs go: {@code chaos.reportDir}, by default chaos/target/chaos-reports. */
public final class Reports {

    private Reports() {
    }

    public static Path dir() {
        Path dir = Path.of(System.getProperty("chaos.reportDir", "target/chaos-reports"));
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create " + dir, e);
        }
    }

    public static void write(String fileName, String content) {
        Path file = dir().resolve(fileName);
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
    }
}
