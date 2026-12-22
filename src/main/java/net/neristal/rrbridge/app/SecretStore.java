package net.neristal.rrbridge.app;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 端末トークンの保存。Windows は DPAPI CurrentUser、それ以外は 0600 ファイル。
 * 保護できないときは平文で保存せず失敗させる。例外文に中身を入れない。
 */
class SecretStore {
    private static final long TIMEOUT_MS = 60000; // 初回のPowerShell起動は10秒近くかかることがある
    // 固定プログラム。データは標準入出力だけで渡し、引数・環境変数・ソースに入れない
    private static final String PROGRAM =
        "$ErrorActionPreference='Stop';$ProgressPreference='SilentlyContinue';"
        + "Add-Type -AssemblyName System.Security;"
        + "$b=[Convert]::FromBase64String([Console]::ReadLine());"
        + "$s=[System.Security.Cryptography.DataProtectionScope]::CurrentUser;"
        + "$r=[System.Security.Cryptography.ProtectedData]::%s($b,$null,$s);"
        + "[Console]::WriteLine([Convert]::ToBase64String($r));";

    void store(File f, String secret) throws IOException {
        AppPaths.atomicWrite(f, protect(secret.getBytes(StandardCharsets.UTF_8)));
        if (!secret.equals(load(f))) throw new IOException("保存した資格情報を読み戻せません");
    }

    String load(File f) throws IOException {
        if (f.length() > 64 * 1024) throw new IOException("資格情報ファイルが不正です");
        return new String(unprotect(Files.readAllBytes(f.toPath())), StandardCharsets.UTF_8);
    }

    /** コードを消費する前に、この環境で保存・読み戻しができるか確かめる */
    void check(File dir) throws IOException {
        File probe = new File(dir, "credential-check");
        try { store(probe, UUID.randomUUID().toString()); } finally { Files.deleteIfExists(probe.toPath()); }
    }

    byte[] protect(byte[] plain) throws IOException { return AppPaths.WINDOWS ? dpapi("Protect", plain) : plain; }
    byte[] unprotect(byte[] stored) throws IOException { return AppPaths.WINDOWS ? dpapi("Unprotect", stored) : stored; }

    private static byte[] dpapi(String method, byte[] input) throws IOException {
        String root = System.getenv("SystemRoot");
        if (root == null) throw new IOException("DPAPIを使えません");
        // 32bit JVM からは Sysnative で64bit版を使う（WindowsDriveGate と同じ）
        File exe = new File(root, "Sysnative\\WindowsPowerShell\\v1.0\\powershell.exe");
        if (!exe.isFile()) exe = new File(root, "System32\\WindowsPowerShell\\v1.0\\powershell.exe");
        if (!exe.isAbsolute() || !exe.isFile()) throw new IOException("DPAPIを使えません");
        String program = Base64.getEncoder().encodeToString(String.format(PROGRAM, method).getBytes(StandardCharsets.UTF_16LE));
        Process p = new ProcessBuilder(exe.getPath(), "-NoLogo", "-NoProfile", "-NonInteractive", "-EncodedCommand", program)
                .redirectErrorStream(true).start();
        try {
            OutputStream o = p.getOutputStream();
            try { o.write((Base64.getEncoder().encodeToString(input) + "\n").getBytes(StandardCharsets.US_ASCII)); } finally { o.close(); }
            return Base64.getDecoder().decode(reply(p).trim());
        } catch (IllegalArgumentException notBase64) {
            throw new IOException("DPAPIの処理に失敗しました");
        } finally { p.destroyForcibly(); }
    }

    static String reply(Process p) throws IOException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        InputStream in = p.getInputStream();
        try {
            while (true) {
                if (System.nanoTime() > end || b.size() > 128 * 1024) throw new IOException("DPAPIの応答がありません");
                if (in.available() > 0 || !p.isAlive()) {
                    int n = in.read(buf);
                    if (n < 0) break;
                    b.write(buf, 0, n);
                } else Thread.sleep(10);
            }
            // 失敗時の出力は秘密を含み得るので表示しない
            if (!p.waitFor(5, TimeUnit.SECONDS) || p.exitValue() != 0) throw new IOException("DPAPIの処理に失敗しました");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("中断されました");
        }
        return new String(b.toByteArray(), StandardCharsets.US_ASCII);
    }
}
