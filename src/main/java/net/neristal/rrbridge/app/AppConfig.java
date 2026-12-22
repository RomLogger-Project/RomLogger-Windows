package net.neristal.rrbridge.app;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.Properties;

/** config.properties と control.token。 */
final class AppConfig {
    private static final String DEFAULT_ROMRAIDER = "C:\\Program Files (x86)\\RomRaider";
    private final AppPaths paths;
    private final Properties p;

    AppConfig(AppPaths paths) throws IOException {
        this.paths = paths;
        p = paths.config.isFile() ? AppPaths.load(paths.config) : new Properties();
    }

    synchronized String romRaiderDir() { return p.getProperty("romraider.dir", DEFAULT_ROMRAIDER); }

    synchronized int agentPort() {
        String v = p.getProperty("agent.port", "18775").trim();
        int n = v.matches("[0-9]{1,5}") ? Integer.parseInt(v) : 0;
        return n >= 1024 && n <= 65535 ? n : 18775;
    }

    /** "true" と明示されたときだけ有効 */
    synchronized boolean remoteEnabled() { return "true".equals(p.getProperty("remote.enabled")); }

    void setRomRaiderDir(String dir) throws IOException { set("romraider.dir", dir); }
    void setRemoteEnabled(boolean on) throws IOException { set("remote.enabled", String.valueOf(on)); }

    private synchronized void set(String key, String value) throws IOException {
        String old = p.getProperty(key);
        p.setProperty(key, value);
        try { AppPaths.save(paths.config, p); }
        catch (IOException e) {
            // 保存失敗時、遠隔変更だけは必ず無効側に倒す
            if (key.equals("remote.enabled")) p.setProperty(key, "false");
            else if (old == null) p.remove(key); else p.setProperty(key, old);
            throw e;
        }
    }

    /** エージェントAPI用の乱数。動作中のエージェントと食い違わないよう、有効なものがあれば使い続ける。 */
    synchronized String controlToken() throws IOException {
        File f = paths.token;
        if (f.isFile() && f.length() < 1024) {
            String t = new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim();
            if (t.matches("[0-9a-f]{64}")) return t;
        }
        byte[] b = new byte[32];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 255));
        AppPaths.atomicWrite(f, s.toString().getBytes(StandardCharsets.US_ASCII));
        return s.toString();
    }
}
