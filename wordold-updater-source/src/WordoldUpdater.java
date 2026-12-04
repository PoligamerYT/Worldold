import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.swing.JDialog;
import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;

public final class WordoldUpdater {
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final long DOWNLOAD_TIMEOUT_NANOS = 120_000_000_000L;

    private static final String SETUP_MANIFEST =
            "https://raw.githubusercontent.com/PoligamerYT/Worldold/refs/heads/main/wordold-updater/latest.properties";

    public static void premain(String configPath) {
        try {
            Path path = Paths.get(configPath).toAbsolutePath();
            Properties config = readConfig(path);
            System.err.println("[Wordold Updater] Checking for updates before Forge starts.");
            if (checkUpdaterRelease() || !update(path, config)) {
                System.exit(0);
            }
        } catch (Exception ex) {
            System.err.println("[Wordold Updater] Startup update failed: " + ex);
        }
    }

    private static boolean checkUpdaterRelease() {
        if (!System.getProperty("os.name", "").startsWith("Windows") || GraphicsEnvironment.isHeadless()) {
            return false;
        }
        try {
            Path jar = Paths.get(WordoldUpdater.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            String installed;
            try (InputStream input = WordoldUpdater.class.getResourceAsStream("/wordold-updater-version.txt")) {
                if (input == null) {
                    throw new IOException("Installed updater has no version.");
                }
                byte[] bytes = new byte[64];
                installed = new String(bytes, 0, input.read(bytes), StandardCharsets.US_ASCII).trim();
            }
            return scheduleSetup(new URL(SETUP_MANIFEST), jar, installed);
        } catch (Exception error) {
            System.err.println("[Wordold Updater] Could not check for an updater release: " + error);
            return false;
        }
    }

    private static boolean scheduleSetup(URL manifest, Path jar, String installed) throws Exception {
        Properties release = new Properties();
        Path staged = Files.createTempFile("worldold-release-", ".part");
        try {
            download(manifest, staged, 16 * 1024);
            try (InputStream input = Files.newInputStream(staged)) {
                release.load(input);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
        String version = required(release, "version");
        if (!newerVersion(version, installed)) {
            return false;
        }
        String expected = required(release, "sha256").toLowerCase(Locale.ROOT);
        if (!expected.matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid installer SHA-256.");
        }
        URL setupUrl = new URL(manifest, required(release, "setup"));
        if (!manifest.getHost().equalsIgnoreCase(setupUrl.getHost())) {
            throw new IOException("Installer must be hosted alongside the release manifest.");
        }
        Path cache = Files.createDirectories(jar.getParent().resolve(".wordold-updater-cache"));
        Path setup = cache.resolve("Worldold Updater Setup-" + version + "-" + expected + ".exe");
        if (!Files.isRegularFile(setup) || !expected.equals(hash(setup))) {
            staged = Files.createTempFile(cache, "Worldold Setup-", ".part");
            try {
                download(setupUrl, staged, MAX_BYTES);
                if (!expected.equals(hash(staged))) {
                    throw new IOException("Installer SHA-256 mismatch.");
                }
                Files.move(staged, setup, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@", 2)[0];
        if (!pid.matches("[1-9][0-9]*")) {
            throw new IOException("Unable to identify the game JVM.");
        }
        new ProcessBuilder(setup.toString(), "--self-update", jar.toString(), pid, version).start();
        System.err.println("[Wordold Updater] Closing Minecraft to install updater " + version + ".");
        return true;
    }

    private static boolean newerVersion(String candidate, String installed) throws IOException {
        String pattern = "[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}";
        if (!candidate.matches(pattern) || !installed.matches(pattern)) {
            throw new IOException("Expected a numeric updater version such as 1.0.0.");
        }
        String[] next = candidate.split("\\.");
        String[] current = installed.split("\\.");
        for (int index = 0; index < next.length; index++) {
            int order = Integer.compare(Integer.parseInt(next[index]), Integer.parseInt(current[index]));
            if (order != 0) {
                return order > 0;
            }
        }
        return false;
    }

    private static boolean update(Path configPath, Properties config) throws Exception {
        Path game = configPath.getParent().resolve(required(config, "gameDir")).normalize();
        Path mods = game.resolve("mods");
        Files.createDirectories(mods);
        Path lockPath = mods.resolve(".wordold-updater.lock");
        try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                System.err.println("[Wordold Updater] Another launch is checking this profile. Closing this launch.");
                return false;
            }
            try (FileLock ignored = lock) {
                Properties release = config;
                String manifestUrl = config.getProperty("manifestUrl", "").trim();
                if (!manifestUrl.isEmpty()) {
                    release = new Properties();
                    Path staged = Files.createTempFile(mods, ".wordold-", ".part");
                    try {
                        download(new URL(manifestUrl), staged, 256 * 1024);
                        try (InputStream input = Files.newInputStream(staged)) {
                            release.load(input);
                        }
                    } finally {
                        Files.deleteIfExists(staged);
                    }
                }
                List<Change> changes = new ArrayList<>();
                for (String key : new TreeSet<>(release.stringPropertyNames())) {
                    if (!key.startsWith("sha256.")) {
                        continue;
                    }
                    String filename = key.substring("sha256.".length());
                    try {
                        Change change = checkMod(mods, filename, required(release, key),
                                required(release, "url." + filename), release);
                        if (!change.current || !change.oldCopies.isEmpty()) {
                            changes.add(change);
                        }
                    } catch (Exception ex) {
                        System.err.println("[Wordold Updater] " + filename + ": " + ex);
                    }
                }
                for (String key : new TreeSet<>(release.stringPropertyNames())) {
                    if (!key.startsWith("file.sha256.")) {
                        continue;
                    }
                    String relative = key.substring("file.sha256.".length());
                    try {
                        Path target = configTarget(game, relative, false);
                        String expected = validatedHash(required(release, key));
                        boolean installed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
                        if (!installed || Files.size(target) > MAX_BYTES || !expected.equals(hash(target))) {
                            changes.add(new Change(target, new URL(required(release, "file.url." + relative)),
                                    expected, installed, false, new LinkedHashMap<>(), relative));
                        }
                    } catch (Exception ex) {
                        System.err.println("[Wordold Updater] " + relative + ": " + ex);
                    }
                }
                Map<Path, String> removals = retiredMods(mods, release);
                if (changes.isEmpty() && removals.isEmpty()) {
                    return true;
                }
                if (GraphicsEnvironment.isHeadless()) {
                    System.err.println("[Wordold Updater] Updates are available. Run Minecraft in a desktop session to review them.");
                    return true;
                }
                if (!reviewChanges(changes, removals)) {
                    System.err.println("[Wordold Updater] Launch canceled.");
                    return false;
                }
                for (Change change : changes) {
                    try {
                        if (!change.current) {
                            installFile(game, change);
                        }
                        for (Map.Entry<Path, String> old : change.oldCopies.entrySet()) {
                            deleteIfUnchanged(old);
                        }
                    } catch (Exception ex) {
                        System.err.println("[Wordold Updater] " + change.target.getFileName() + ": " + ex);
                    }
                }
                for (Map.Entry<Path, String> retired : removals.entrySet()) {
                    try {
                        deleteIfUnchanged(retired);
                    } catch (Exception ex) {
                        System.err.println("[Wordold Updater] " + retired.getKey().getFileName() + ": " + ex);
                    }
                }
                return true;
            }
        }
    }

    private static boolean reviewChanges(List<Change> changes, Map<Path, String> removals) throws Exception {
        StringBuilder description = new StringBuilder();
        for (Change change : changes) {
            if (!change.current) {
                description.append(change.installed || !change.oldCopies.isEmpty() ? "Update: " : "New: ")
                        .append(change.configPath == null ? change.target.getFileName().toString() : change.configPath).append('\n');
            }
            for (Path old : change.oldCopies.keySet()) {
                description.append("Remove old copy: ").append(old.getFileName()).append('\n');
            }
        }
        for (Path removed : removals.keySet()) {
            description.append("Remove: ").append(removed.getFileName()).append((char) 10);
        }
        if (System.getProperty("os.name", "").startsWith("Mac")) {
            return reviewInSeparateJvm(description.toString());
        }
        return showReview(description.toString());
    }

    private static boolean reviewInSeparateJvm(String description) throws Exception {
        Path java = Paths.get(System.getProperty("java.home"), "bin", "java");
        Path jar = Paths.get(WordoldUpdater.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path changes = Files.createTempFile("worldold-review-", ".txt");
        try {
            Files.write(changes, description.getBytes(StandardCharsets.UTF_8));
            // Minecraft starts on the first macOS thread. Swing needs that thread in its own JVM.
            Process review = new ProcessBuilder(java.toString(), "-cp", jar.toString(),
                    WordoldUpdater.class.getName(), "--review", changes.toString()).inheritIO().start();
            try {
                if (!review.waitFor(5, TimeUnit.MINUTES)) {
                    throw new IOException("The update review did not finish in time.");
                }
                int result = review.exitValue();
                if (result == 0 || result == 2) {
                    return result == 0;
                }
                throw new IOException("Could not open the update review (exit " + result + ").");
            } finally {
                if (review.isAlive()) {
                    review.destroyForcibly();
                }
            }
        } finally {
            Files.deleteIfExists(changes);
        }
    }

    public static void main(String[] args) {
        if (args.length != 2 || !"--review".equals(args[0])) {
            System.exit(1);
            return;
        }
        try {
            String description = new String(Files.readAllBytes(Paths.get(args[1])), StandardCharsets.UTF_8);
            System.exit(showReview(description) ? 0 : 2);
        } catch (Exception error) {
            System.err.println("[Wordold Updater] Update review failed: " + error);
            System.exit(1);
        }
    }

    private static boolean showReview(String description) throws Exception {
        Object[] buttons = {"Apply", "Close Game"};
        boolean[] applied = {false};
        SwingUtilities.invokeAndWait(() -> {
            JTextArea list = new JTextArea(description, 14, 52);
            list.setEditable(false);
            list.setCaretPosition(0);
            JOptionPane pane = new JOptionPane(
                    new Object[]{"Review the mod changes before Minecraft starts.", new JScrollPane(list)},
                    JOptionPane.INFORMATION_MESSAGE, JOptionPane.DEFAULT_OPTION, null, buttons, buttons[1]);
            JDialog dialog = pane.createDialog(null, "Worldold Updater");
            try {
                dialog.setAlwaysOnTop(true);
                dialog.setVisible(true);
                applied[0] = buttons[0].equals(pane.getValue());
            } finally {
                dialog.dispose();
            }
        });
        return applied[0];
    }

    private static final class Change {
        final Path target;
        final URL source;
        final String expected;
        final boolean installed;
        final boolean current;
        final Map<Path, String> oldCopies;
        final String configPath;

        Change(Path target, URL source, String expected, boolean installed, boolean current,
                Map<Path, String> oldCopies, String configPath) {
            this.target = target;
            this.source = source;
            this.expected = expected;
            this.installed = installed;
            this.current = current;
            this.oldCopies = oldCopies;
            this.configPath = configPath;
        }
    }

    private static final Pattern JSON_TOKEN = Pattern.compile(
            "\\G[ \\t\\r\\n]*(?:([{}:,])|\"((?:[^\"\\\\\\x00-\\x1f]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+)\")");
    private static final Pattern JSON_ESCAPE = Pattern.compile("\\\\(u[0-9a-fA-F]{4}|.)");

    private static Properties readConfig(Path path) throws IOException {
        Properties config = new Properties();
        if (!path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")) {
            try (InputStream input = Files.newInputStream(path)) {
                config.load(input);
            }
            return config;
        }

        if (Files.size(path) > 64 * 1024) {
            throw new IOException("Configuration exceeds 64 KiB");
        }
        String source = new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
        if (source.startsWith("\uFEFF")) {
            source = source.substring(1);
        }
        Matcher tokens = JSON_TOKEN.matcher(source);
        expect(tokens, "{");
        if (!tokens.find()) {
            throw invalidJson();
        }
        if (!"}".equals(tokens.group(1))) {
            do {
                String key = jsonString(tokens);
                expect(tokens, ":");
                if (!tokens.find() || config.setProperty(key, jsonString(tokens)) != null
                        || !tokens.find()) {
                    throw invalidJson();
                }
                if ("}".equals(tokens.group(1))) {
                    break;
                }
                if (!",".equals(tokens.group(1)) || !tokens.find()) {
                    throw invalidJson();
                }
            } while (true);
        }
        if (!source.substring(tokens.end()).matches("[ \\t\\r\\n]*")) {
            throw invalidJson();
        }
        return config;
    }

    private static void expect(Matcher tokens, String punctuation) throws IOException {
        if (!tokens.find() || !punctuation.equals(tokens.group(1))) {
            throw invalidJson();
        }
    }

    private static String jsonString(Matcher token) throws IOException {
        String value = token.group(2);
        if (value == null) {
            throw invalidJson();
        }
        Matcher escapes = JSON_ESCAPE.matcher(value);
        StringBuffer result = new StringBuffer();
        while (escapes.find()) {
            String code = escapes.group(1);
            char character = code.length() == 5 ? (char) Integer.parseInt(code.substring(1), 16)
                    : decodeEscape(code.charAt(0));
            escapes.appendReplacement(result, Matcher.quoteReplacement(String.valueOf(character)));
        }
        return escapes.appendTail(result).toString();
    }

    private static char decodeEscape(char escape) {
        switch (escape) {
            case 'b': return '\b';
            case 'f': return '\f';
            case 'n': return '\n';
            case 'r': return '\r';
            case 't': return '\t';
            default: return escape;
        }
    }

    private static IOException invalidJson() {
        return new IOException("Expected a JSON object with unique keys and string values");
    }

    private static boolean validModFilename(String filename) {
        return filename.toLowerCase(Locale.ROOT).endsWith(".jar")
                && filename.chars().noneMatch(c -> c < 32 || "<>:\"/\\|?*".indexOf(c) >= 0);
    }

    private static Map<Path, String> retiredMods(Path mods, Properties release) {
        Map<Path, String> removals = new LinkedHashMap<>();
        for (String key : new TreeSet<>(release.stringPropertyNames())) {
            if (!key.startsWith("remove.")) {
                continue;
            }
            String filename = key.substring("remove.".length());
            if (!validModFilename(filename) || activeModFilename(filename, release)) {
                continue;
            }
            Path path = mods.resolve(filename);
            try {
                String actual = matchedHash(path, release.getProperty(key));
                if (actual != null) {
                    removals.put(path, actual);
                }
            } catch (Exception error) {
                System.err.println("[Wordold Updater] Cannot check retired mod " + filename + ": " + error);
            }
        }
        return removals;
    }

    private static boolean activeModFilename(String filename, Properties release) {
        return release.stringPropertyNames().stream()
                .anyMatch(active -> active.equalsIgnoreCase("sha256." + filename));
    }

    private static String matchedHash(Path path, String hashes) throws Exception {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES) {
            return null;
        }
        String actual = hash(path);
        for (String expected : hashes.split(",")) {
            if (actual.equalsIgnoreCase(expected.trim())) {
                return actual;
            }
        }
        return null;
    }

    private static void deleteIfUnchanged(Map.Entry<Path, String> removal) throws Exception {
        Path path = removal.getKey();
        if (matchedHash(path, removal.getValue()) != null) {
            Files.delete(path);
            System.err.println("[Wordold Updater] Removed: " + path.getFileName());
        }
    }

    private static Map<Path, String> knownCopies(Path mods, String target, Properties release)
            throws Exception {
        Map<Path, String> copies = new LinkedHashMap<>();
        String prefix = "replace." + target + "|";
        for (String key : new TreeSet<>(release.stringPropertyNames())) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String filename = key.substring(prefix.length());
            if (!validModFilename(filename) || filename.equalsIgnoreCase(target)
                    || activeModFilename(filename, release)) {
                continue;
            }
            Path old = mods.resolve(filename);
            String actual = matchedHash(old, release.getProperty(key));
            if (actual != null) {
                copies.put(old, actual);
            }
        }
        return copies;
    }

    private static String required(Properties config, String key) throws IOException {
        String value = config.getProperty(key, "").trim();
        if (value.isEmpty()) {
            throw new IOException("Missing setting " + key);
        }
        return value;
    }

    private static Change checkMod(Path mods, String filename, String expected, String source,
            Properties release) throws Exception {
        if (!validModFilename(filename)) {
            throw new IOException("Expected a plain .jar filename");
        }
        expected = validatedHash(expected);
        Path target = mods.resolve(filename);
        boolean installed = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (installed && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Destination is not a regular file");
        }
        boolean current = installed && Files.size(target) <= MAX_BYTES && expected.equals(hash(target));
        Map<Path, String> oldCopies = knownCopies(mods, filename, release);
        return new Change(target, new URL(source), expected, installed, current, oldCopies, null);
    }

    private static String validatedHash(String expected) throws IOException {
        if (!expected.matches("[a-fA-F0-9]{64}")) {
            throw new IOException("Expected a 64-digit SHA-256 hash");
        }
        return expected.toLowerCase(Locale.ROOT);
    }

    private static Path configTarget(Path game, String relative, boolean createParents) throws IOException {
        String[] parts = relative.split("/", -1);
        if (parts.length < 2 || !"config".equals(parts[0])) {
            throw new IOException("Expected a file under config/");
        }
        for (String part : parts) {
            if (part.isEmpty() || part.endsWith(".") || part.endsWith(" ")
                    || part.chars().anyMatch(c -> c < 32 || "<>:\"\\|?*".indexOf(c) >= 0)) {
                throw new IOException("Invalid config path");
            }
        }
        Path target = game;
        for (int index = 0; index < parts.length; index++) {
            target = target.resolve(parts[index]);
            boolean last = index == parts.length - 1;
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (last ? !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                        : !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Config path contains a link or unexpected file type");
                }
            } else if (!last && createParents) {
                Files.createDirectory(target);
            }
        }
        return target;
    }

    private static void installFile(Path game, Change change) throws Exception {
        Path target = change.configPath == null ? change.target : configTarget(game, change.configPath, true);
        Path staged = Files.createTempFile(target.getParent(), ".wordold-", ".part");
        try {
            download(change.source, staged, MAX_BYTES);
            if (!change.expected.equals(hash(staged))) {
                throw new IOException("SHA-256 mismatch, leaving the installed file intact");
            }
            if (change.configPath == null) {
                try (JarFile jar = new JarFile(staged.toFile())) {
                    if (jar.size() == 0) {
                        throw new IOException("Downloaded JAR is empty");
                    }
                }
            } else {
                configTarget(game, change.configPath, false);
            }
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            System.err.println("[Wordold Updater] Installed: " + target.getFileName());
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static String hash(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        try (InputStream input = Files.newInputStream(file)) {
            int count;
            while ((count = input.read(buffer)) != -1) {
                digest.update(buffer, 0, count);
            }
        }
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest.digest()) {
            hex.append(Character.forDigit((value & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(value & 15, 16));
        }
        return hex.toString();
    }

    private static void download(URL url, Path staged, long maxBytes) throws IOException {
        for (int redirects = 0; redirects <= 5; redirects++) {
            URL next = downloadResponse(url, staged, maxBytes);
            if (next == null) {
                return;
            }
            url = next;
        }
        throw new IOException("Too many download redirects");
    }

    private static URL downloadResponse(URL url, Path staged, long maxBytes) throws IOException {
        if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo() != null) {
            throw new IOException("Downloads require HTTPS without URL credentials");
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        long start = System.nanoTime();
        try {
            int status = connection.getResponseCode();
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                String location = connection.getHeaderField("Location");
                if (location == null || location.isEmpty()) {
                    throw new IOException("Download redirect has no Location header");
                }
                return new URL(url, location);
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw new IOException("Download returned HTTP " + status);
            }
            if (connection.getContentLengthLong() > maxBytes) {
                throw new IOException("Download exceeds " + maxBytes + " bytes");
            }
            try (InputStream input = connection.getInputStream();
                    OutputStream output = Files.newOutputStream(staged)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > maxBytes) {
                        throw new IOException("Download exceeds " + maxBytes + " bytes");
                    }
                    if (System.nanoTime() - start > DOWNLOAD_TIMEOUT_NANOS) {
                        throw new IOException("Download exceeded its time limit");
                    }
                    output.write(buffer, 0, count);
                }
            }
            return null;
        } finally {
            connection.disconnect();
        }
    }
}
