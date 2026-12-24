package net.neristal.rrbridge.app;

import java.io.File;

/** CI専用（配布物に入れない）。画面の「RomRaiderを起動」と同じ Launcher を、配布ZIPの中のjarで呼ぶ。 */
public final class LaunchProbe {
    public static void main(String[] args) throws Exception {
        AppPaths paths = AppPaths.fromSystem();
        new Launcher(paths, new AppConfig(paths), Launcher.defaultBridge()).launch();
        System.out.println("LAUNCHED");
    }
}
