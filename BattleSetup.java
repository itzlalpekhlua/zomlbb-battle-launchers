import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public class BattleSetup {
    // Paste the one-time setup code here or set ZOMLBB_SETUP_CODE on your host.
    private static final String SETUP_CODE = "";
    private static final String SITE = "https://zoml.mizodevelopment.com";
    private static final String RELEASE = "v1.0.3-direct-tls";
    private static final int MAX_BYTES = 24 * 1024 * 1024;

    private static HttpURLConnection fetch(String path, String code) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(SITE + path).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        if (code != null) {
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Authorization", "Bearer " + code);
        }
        try {
            int status = connection.getResponseCode();
            if (status == 200) {
                return connection;
            }
            if (status == 401) {
                throw new IOException("Invalid, expired, or used battle setup code.");
            }
            throw new IOException("ZOMLBB setup server returned HTTP " + status + ".");
        } catch (IOException error) {
            connection.disconnect();
            throw error;
        }
    }

    private static Path setup(Path cache, String code) throws Exception {
        String identity;
        try (InputStream source = new java.io.ByteArrayInputStream(code.getBytes(StandardCharsets.UTF_8))) {
            identity = checksum(source, null);
        }
        Path config = cache.resolve("worker-" + identity + ".env");
        if (!Files.isRegularFile(config)) {
            HttpURLConnection connection = fetch("/battle/setup", code);
            byte[] data;
            try (InputStream source = connection.getInputStream()) {
                data = source.readNBytes(4097);
            } finally {
                connection.disconnect();
            }
            String settings = new String(data, StandardCharsets.UTF_8);
            if (data.length > 4096 || !settings.startsWith("JOY_BATTLE_LOBBY_URL=https://") ||
                    !settings.contains("\nJOY_BATTLE_CONTROL_TOKEN=")) {
                throw new IOException("Invalid battle worker settings.");
            }
            Path temporary = Files.createTempFile(cache, "setup-", ".tmp");
            try {
                Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rw-------"));
                Files.write(temporary, data);
                Files.move(temporary, config, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"));
        return config;
    }

    private static String checksum(InputStream source, OutputStream target) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[32 * 1024];
        int count = 0;
        for (int size; (size = source.read(buffer)) != -1; ) {
            count += size;
            if (count > MAX_BYTES) {
                throw new IOException("Battle worker exceeded the size limit.");
            }
            digest.update(buffer, 0, size);
            if (target != null) {
                target.write(buffer, 0, size);
            }
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) {
            hex.append(Character.forDigit((value & 0xff) >> 4, 16));
            hex.append(Character.forDigit(value & 0x0f, 16));
        }
        return hex.toString();
    }

    private static void run() throws Exception {
        String code = System.getenv("ZOMLBB_SETUP_CODE");
        code = (code == null || code.isBlank() ? SETUP_CODE : code).trim();
        if (!code.matches("[A-Za-z0-9_-]{32}")) {
            throw new IOException("Paste your setup code into SETUP_CODE or set ZOMLBB_SETUP_CODE.");
        }
        String machine = System.getProperty("os.arch");
        boolean isAMD64 = "amd64".equals(machine) || "x86_64".equals(machine);
        boolean isARM64 = "aarch64".equals(machine) || "arm64".equals(machine);
        if (!"Linux".equals(System.getProperty("os.name")) || (!isAMD64 && !isARM64)) {
            throw new IOException("Requires Linux AMD64 or ARM64.");
        }
        String arch = isAMD64 ? "amd64" : "arm64";
        String expected = isAMD64 ? "e3cd8f5ff125611a80942841fc99e6a8187c9d37fde14ed02eeb845b8e96d419" : "5ecbb43d13dcaddd501b73e98981a276926b390d8b612bcdae336d298150e9f5";
        String filename = "zomlbb-battle-linux-" + arch;
        String cacheSetting = System.getenv("ZOMLBB_CACHE_DIR");
        String xdg = System.getenv("XDG_CACHE_HOME");
        Path cache = (cacheSetting != null && !cacheSetting.isEmpty() ? Path.of(cacheSetting)
                : (xdg != null && !xdg.isEmpty() ? Path.of(xdg) : Path.of(System.getProperty("user.home"), ".cache"))
                        .resolve("zomlbb-battle")).toAbsolutePath();
        Files.createDirectories(cache, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path executable = cache.resolve(RELEASE + "-" + filename);
        boolean valid = false;
        if (Files.exists(executable) && Files.size(executable) <= MAX_BYTES) {
            try (InputStream cached = Files.newInputStream(executable)) {
                valid = checksum(cached, null).equals(expected);
            }
        }
        if (!valid) {
            System.out.println("Downloading ZOMLBB battle worker for Linux " + arch + "…");
            Path temporary = Files.createTempFile(cache, "battle-", ".tmp");
            try {
                HttpURLConnection connection = fetch("/downloads/battle/" + RELEASE + "/" + filename, null);
                try (InputStream source = connection.getInputStream();
                        OutputStream target = Files.newOutputStream(temporary)) {
                    if (!checksum(source, target).equals(expected)) {
                        throw new IOException("Battle worker SHA-256 verification failed.");
                    }
                } finally {
                    connection.disconnect();
                }
                Files.setPosixFilePermissions(temporary, PosixFilePermissions.fromString("rwx------"));
                Files.move(temporary, executable, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwx------"));
        Path config = setup(cache, code);
        System.out.println("Starting ZOMLBB battle worker " + RELEASE + " (Linux " + arch + ")…");
        ProcessBuilder command = new ProcessBuilder(executable.toString(), "worker", config.toString()).inheritIO();
        for (String key : new String[]{"ZOMLBB_SETUP_CODE", "JOY_BATTLE_LOBBY_URL", "JOY_BATTLE_CONTROL_TOKEN", "JOY_BATTLE_TUNNEL_TOKEN"}) {
            command.environment().remove(key);
        }
        Process worker = command.start();
        Thread shutdown = new Thread(() -> {
            worker.destroy();
            try {
                if (!worker.waitFor(7, TimeUnit.SECONDS)) {
                    worker.destroyForcibly();
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                worker.destroyForcibly();
            }
        });
        Runtime.getRuntime().addShutdownHook(shutdown);
        int status = worker.waitFor();
        try {
            Runtime.getRuntime().removeShutdownHook(shutdown);
        } catch (IllegalStateException shuttingDown) {
            return;
        }
        System.exit(status);
    }

    public static void main(String[] args) {
        try {
            run();
        } catch (Exception failure) {
            System.err.println(failure.getMessage());
            System.exit(1);
        }
    }
}
