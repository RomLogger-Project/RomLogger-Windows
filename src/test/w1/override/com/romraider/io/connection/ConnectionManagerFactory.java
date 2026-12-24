package com.romraider.io.connection;

/** 試験専用。FakeEcuAgent がクラス読込時に本物と差し替え、OpenPort の代わりに合成ECUへ接続する。 */
public final class ConnectionManagerFactory {
    private ConnectionManagerFactory() {}

    public static ConnectionManager getManager(String portName, ConnectionProperties properties) {
        return new net.neristal.rrbridge.w1test.FakeEcu();
    }
}
