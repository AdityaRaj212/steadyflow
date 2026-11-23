package dev.adityaraj.steadyflow.chaos.harness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Builds the application and test-receiver images from this checkout, once per test JVM, with the
 * {@code docker} CLI. The ADR 0019 spike found that Testcontainers' {@code ImageFromDockerfile} couldn't build
 * {@code deploy/Dockerfile}, which also needs BuildKit for its Maven cache mount; the CLI does what Compose does.
 * Rebuilding an unchanged checkout reuses Docker's layer cache and takes seconds.
 */
public final class Images {

    public static final String APP = "steadyflow/webhook-service:chaos";
    public static final String RECEIVER = "steadyflow/test-receiver:chaos";

    private static boolean built;

    private Images() {
    }

    public static synchronized void build() {
        if (built) {
            return;
        }
        Path root = repoRoot();
        Path log = Reports.dir().resolve("image-build.log");
        docker(root, log, "build", "-f", "deploy/Dockerfile", "-t", APP, ".");
        docker(root, log, "build", "-f", "deploy/receiver.Dockerfile", "-t", RECEIVER, ".");
        built = true;
    }

    /** The checkout to build from: {@code chaos.repoRoot}, which the chaos Maven profile sets. */
    static Path repoRoot() {
        String configured = System.getProperty("chaos.repoRoot");
        if (configured == null) {
            throw new IllegalStateException("chaos.repoRoot is not set; run the suite with ./mvnw -pl chaos verify -Pchaos");
        }
        Path root = Path.of(configured).toAbsolutePath().normalize();
        if (!Files.isRegularFile(root.resolve("deploy/Dockerfile"))) {
            throw new IllegalStateException("chaos.repoRoot " + root + " has no deploy/Dockerfile");
        }
        return root;
    }

    private static void docker(Path directory, Path log, String... args) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.addAll(List.of(args));
        Process process;
        try {
            Files.createDirectories(log.getParent());
            process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        } catch (IOException e) {
            throw new IllegalStateException("could not run " + String.join(" ", command)
                    + " (is the docker CLI on PATH?)", e);
        }
        try {
            if (!process.waitFor(20, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IllegalStateException(String.join(" ", command) + " took over 20 minutes; see " + log);
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while building images", e);
        }
        if (process.exitValue() != 0) {
            throw new IllegalStateException(String.join(" ", command) + " failed with exit code " + process.exitValue()
                    + "; see " + log);
        }
    }
}
