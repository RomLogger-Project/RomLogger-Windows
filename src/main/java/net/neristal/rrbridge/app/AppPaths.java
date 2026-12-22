package net.neristal.rrbridge.app;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

/** データディレクトリの配置（設計書§2）と、原子的なファイル置換。 */
final class AppPaths {
    static final String VERSION = "1.0.0-w1";
    static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");
    static final String UUID_RE = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    final File data, config, token, binding, bindings, lock, logs;

    AppPaths(File data) {
        this.data = data.getAbsoluteFile();
        config = new File(this.data, "config.properties");
        token = new File(this.data, "control.token");
        binding = new File(this.data, "binding.properties");
        bindings = new File(this.data, "bindings");
        lock = new File(this.data, "app.lock");
        logs = new File(this.data, "logs");
    }

    static AppPaths fromSystem() {
        String dir = System.getProperty("romlogger.data");
        if (dir != null && !dir.trim().isEmpty()) return new AppPaths(new File(dir));
        String local = System.getenv("LOCALAPPDATA");
        return new AppPaths(WINDOWS && local != null && !local.isEmpty() ? new File(local, "RomLogger")
                : new File(System.getProperty("user.home"), ".local/share/RomLogger"));
    }

    static String time(long ms) { return TIME.format(Instant.ofEpochMilli(ms)); }

    static void mkdirs(File dir) throws IOException {
        if (dir.isDirectory()) return;
        Files.createDirectories(dir.toPath(), attrs("rwx------"));
    }

    private static FileAttribute<?>[] attrs(String mode) {
        return POSIX ? new FileAttribute<?>[] {PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(mode))} : new FileAttribute<?>[0];
    }

    /** 一時ファイルへ書いてfsyncし、置き換える。失敗したら元のファイルは変わらない。作成時から所有者のみ（POSIX）。 */
    static void atomicWrite(File target, byte[] content) throws IOException {
        mkdirs(target.getParentFile());
        Path tmp = new File(target.getPath() + ".tmp").toPath();
        Files.deleteIfExists(tmp);
        try {
            Set<OpenOption> options = new HashSet<OpenOption>(Arrays.asList(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
            FileChannel c = FileChannel.open(tmp, options, attrs("rw-------"));
            try {
                ByteBuffer b = ByteBuffer.wrap(content);
                while (b.hasRemaining()) c.write(b);
                c.force(true);
            } finally { c.close(); }
            for (int attempt = 0; ; attempt++) {
                try { Files.move(tmp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); break; }
                catch (AtomicMoveNotSupportedException | NoSuchFileException fatal) { throw fatal; }
                catch (IOException busy) { // Windowsでは相手が読んでいる瞬間だけ失敗する
                    if (attempt >= 20) throw busy;
                    try { Thread.sleep(25); } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw busy; }
                }
            }
        } finally { Files.deleteIfExists(tmp); }
        if (POSIX) {
            FileChannel d = FileChannel.open(target.getParentFile().toPath(), StandardOpenOption.READ);
            try { d.force(true); } finally { d.close(); }
        }
    }

    static Properties load(File f) throws IOException {
        Properties p = new Properties();
        java.io.InputStream in = Files.newInputStream(f.toPath());
        try { p.load(in); } catch (IllegalArgumentException e) { throw new IOException("properties破損"); } finally { in.close(); }
        return p;
    }

    static void save(File f, Properties p) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        p.store(b, null); // 非ASCIIは \\uXXXX になるので読み手の文字コードに依存しない
        atomicWrite(f, b.toByteArray());
    }
}
