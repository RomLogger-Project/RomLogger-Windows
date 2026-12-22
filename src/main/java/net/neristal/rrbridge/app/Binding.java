package net.neristal.rrbridge.app;

import java.io.File;

/** 登録1回分の割当。device_id ごとに別ディレクトリを使い、再登録で旧データが新しい割当へ混ざらないようにする。 */
public final class Binding {
    /** Server の origin（https://host[:port]） */
    public final String server;
    public final String deviceId, vehicleId, vehicleName;
    /** <data>/bindings/<device_id> */
    public final File dir;

    public Binding(String server, String deviceId, String vehicleId, String vehicleName, File dir) {
        this.server = server;
        this.deviceId = deviceId;
        this.vehicleId = vehicleId;
        this.vehicleName = vehicleName;
        this.dir = dir;
    }
}
