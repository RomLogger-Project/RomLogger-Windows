package net.neristal.rrbridge.app;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** binding.properties と端末トークン。binding.properties の置換が登録の確定点。 */
class BindingStore {
    final AppPaths paths;
    final SecretStore secrets;

    BindingStore(AppPaths paths, SecretStore secrets) {
        this.paths = paths;
        this.secrets = secrets;
    }

    /** 未登録なら null。壊れていれば例外（推測で直さない）。 */
    synchronized Binding load() throws IOException {
        if (!paths.binding.exists()) return null;
        Properties p = AppPaths.load(paths.binding);
        String server = p.getProperty("server"), device = p.getProperty("device_id", ""), vehicle = p.getProperty("vehicle_id", "");
        if (!device.matches(AppPaths.UUID_RE) || !vehicle.matches(AppPaths.UUID_RE)) throw new IOException("binding.properties が不正です");
        try { server = WireClient.checkOrigin(server).toString(); }
        catch (IllegalArgumentException e) { throw new IOException("binding.properties が不正です"); }
        return new Binding(server, device, vehicle, p.getProperty("vehicle_name", ""), new File(paths.bindings, device));
    }

    /** 資格情報を先に保存・読み戻し確認し、最後に binding.properties を置き換える。途中で失敗したら旧割当のまま。 */
    synchronized Binding save(String server, String device, String vehicle, String name, String token) throws IOException {
        File dir = new File(paths.bindings, device), credential = new File(dir, "credential");
        if (credential.exists()) throw new IOException("同じ端末IDの資格情報が既にあります");
        boolean done = false;
        try {
            secrets.store(credential, token);
            Properties p = new Properties();
            p.setProperty("server", server);
            p.setProperty("device_id", device);
            p.setProperty("vehicle_id", vehicle);
            p.setProperty("vehicle_name", name);
            p.setProperty("ecu_ids", "");
            writeBinding(p);
            done = true;
            return new Binding(server, device, vehicle, name, dir);
        } finally {
            if (!done) Files.deleteIfExists(credential.toPath());
        }
    }

    void writeBinding(Properties p) throws IOException { AppPaths.save(paths.binding, p); }

    String token(Binding b) throws IOException { return secrets.load(new File(b.dir, "credential")); }

    synchronized List<String> ecuIds() throws IOException {
        List<String> ids = new ArrayList<String>();
        for (String s : AppPaths.load(paths.binding).getProperty("ecu_ids", "").split(",")) if (!s.trim().isEmpty()) ids.add(s.trim());
        return ids;
    }

    /** 許可するECU IDを追加する。b が現在の割当でなくなっていたら何もしない。 */
    synchronized void allowEcu(Binding b, String ecuId) throws IOException {
        if (ecuId == null || !ecuId.matches("[A-Za-z0-9._-]{1,64}") || ecuId.equals("-")) throw new IOException("ECU IDの形式が不正です");
        Properties p = AppPaths.load(paths.binding);
        if (!b.deviceId.equals(p.getProperty("device_id"))) return;
        List<String> ids = ecuIds();
        if (ids.contains(ecuId)) return;
        ids.add(ecuId);
        StringBuilder s = new StringBuilder();
        for (String id : ids) s.append(s.length() == 0 ? "" : ",").append(id);
        p.setProperty("ecu_ids", s.toString());
        writeBinding(p);
    }
}
