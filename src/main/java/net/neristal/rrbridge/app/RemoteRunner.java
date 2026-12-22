package net.neristal.rrbridge.app;

import java.io.File;
import java.util.Map;

/** 遠隔計画クライアント（app.remote、W1-D）との継ぎ目。実装は設計書§5の RemotePlanClient。 */
interface RemoteRunner extends AutoCloseable {
    long pollOnce() throws Exception;
    Map<String, Object> status();
    void acknowledgeUnknown(String commandId) throws Exception;
    @Override void close();

    /** RemotePlanClient.Gate と同じ3メソッド */
    interface Gate {
        boolean remoteEnabled();
        boolean suspendRemote();
        boolean profileRegistered(String profileRevisionId);
    }

    interface Factory { RemoteRunner create(Binding b, WireClient server, WireClient agent, Gate gate, File commandsDb) throws Exception; }
}
