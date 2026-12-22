package net.neristal.rrbridge.app;

import java.awt.BorderLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.Callable;
import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.UIManager;

/** 1枚だけの画面。通信・起動は SwingWorker で行い、EDTを止めない。 */
final class MainWindow {
    private static final String TITLE = "RomLogger";
    private final AppService service;
    private final JFrame frame = new JFrame(TITLE);
    private final JTextField url = new JTextField(32), code = new JTextField(12), dir = new JTextField(32);
    private final JButton pair = new JButton("登録"), browse = new JButton("参照…"), launch = new JButton("RomRaiderを起動"),
            allow = new JButton("このECUを許可…"), confirm = new JButton("結果不明を確認済みにする…");
    private final JCheckBox remote = new JCheckBox("承認済みの計測計画を遠隔から受け取り、計測項目を変更する");
    private final String[] names = {"登録", "Server接続", "記録", "最終同期", "未送信件数", "隔離件数", "遠隔計測変更"};
    private final JLabel[] values = new JLabel[names.length];
    private final JTextArea message = area(), error = area();
    private AppService.View view = new AppService.View();

    static void alert(String text) {
        try { SwingUtilities.invokeAndWait(() -> JOptionPane.showMessageDialog(null, text, TITLE, JOptionPane.WARNING_MESSAGE)); }
        catch (Exception ignored) { /* 標準エラーには出力済み */ }
    }

    static void open(AppService service) throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { /* 既定の見た目で続ける */ }
            new MainWindow(service).show();
        });
    }

    MainWindow(AppService service) {
        this.service = service;
        JPanel p = new JPanel(new GridBagLayout());
        p.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        int y = 0;
        row(p, y++, "Server URL", url, null);
        row(p, y++, "ペアリングコード", code, pair);
        row(p, y++, "RomRaiderの場所", dir, browse);
        row(p, y++, "", launch, null);
        row(p, y++, "", remote, null);
        row(p, y++, "", message, null);
        for (int i = 0; i < names.length; i++)
            row(p, y++, names[i], values[i] = new JLabel(" "), names[i].equals("記録") ? allow : names[i].equals("遠隔計測変更") ? confirm : null);
        row(p, y++, "直近のエラー", error, null);
        row(p, y, "", new JLabel("この画面を閉じると送信は止まりますが、記録は続きます。次に開いたときに続きから送ります。"), null);
        frame.add(p, BorderLayout.CENTER);

        dir.setText(service.config.romRaiderDir());
        remote.setSelected(service.config.remoteEnabled());
        allow.setVisible(false);
        confirm.setVisible(false);
        pair.addActionListener(e -> pair());
        code.addActionListener(e -> pair());
        browse.addActionListener(e -> browse());
        launch.addActionListener(e -> launch());
        remote.addActionListener(e -> remote());
        allow.addActionListener(e -> allow());
        confirm.addActionListener(e -> confirmUnknown());
    }

    private static JTextArea area() {
        JTextArea a = new JTextArea(2, 44);
        a.setEditable(false);
        a.setLineWrap(true);
        a.setOpaque(false);
        a.setFont(UIManager.getFont("Label.font"));
        return a;
    }

    private static void row(JPanel p, int y, String name, JComponent c, JComponent side) {
        GridBagConstraints g = new GridBagConstraints();
        g.gridy = y;
        g.insets = new Insets(3, 4, 3, 4);
        g.anchor = GridBagConstraints.WEST;
        p.add(new JLabel(name), g);
        g.gridx = 1;
        g.weightx = 1;
        g.gridwidth = side == null ? 2 : 1;
        if (!(c instanceof JButton)) g.fill = GridBagConstraints.HORIZONTAL;
        p.add(c, g);
        if (side != null) { g.gridx = 2; g.weightx = 0; g.gridwidth = 1; g.fill = GridBagConstraints.NONE; p.add(side, g); }
    }

    private void show() {
        refresh();
        if (view.binding != null) url.setText(view.binding.server);
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.addWindowListener(new java.awt.event.WindowAdapter() {
            @Override public void windowClosed(java.awt.event.WindowEvent e) { System.exit(0); } // 未送信はDBに残っている
        });
        frame.pack();
        frame.setLocationRelativeTo(null);
        frame.setVisible(true);
        new Timer(1000, e -> refresh()).start();
    }

    private void refresh() {
        AppService.View v = view = service.view();
        String[] t = {
            v.binding == null ? "未登録" : v.binding.vehicleName + "（端末 " + v.binding.deviceId.substring(0, 8) + "）",
            Labels.server(v), Labels.recording(v.agent) + (v.ecuToAllow == null ? "" : "（ECU ID " + v.ecuToAllow + "）"),
            Labels.local(v.totals.lastSync), Labels.unsent(v.totals),
            v.totals.quarantined + " 件" + (v.totals.quarantined > 0 ? "（Serverに拒否された記録。このPCに保存されています）" : ""), Labels.remote(v)};
        for (int i = 0; i < t.length; i++) values[i].setText(t[i].isEmpty() ? " " : t[i]);
        String errors = v.errors.isEmpty() ? "なし" : v.errors.get(0) + (v.errors.size() > 1 ? "（ほか " + (v.errors.size() - 1) + " 件）" : "");
        if (!errors.equals(error.getText())) error.setText(errors);
        allow.setVisible(v.ecuToAllow != null);
        confirm.setVisible(Labels.unknown(v) != null);
        if (remote.isEnabled()) remote.setSelected(v.remoteEnabled); // Server側からの停止も反映する
    }

    /** 時間のかかる処理を裏で行い、結果の文を表示する */
    private void work(JComponent source, String busy, Callable<String> job) {
        source.setEnabled(false);
        message.setText(busy);
        new SwingWorker<String, Void>() {
            @Override protected String doInBackground() throws Exception { return job.call(); }
            @Override protected void done() {
                source.setEnabled(true);
                try { message.setText(get()); } catch (Exception e) { message.setText("処理に失敗しました。もう一度お試しください"); }
                refresh();
            }
        }.execute();
    }

    private boolean ask(String text) {
        return JOptionPane.showConfirmDialog(frame, text, TITLE, JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.OK_OPTION;
    }

    private void pair() {
        if (!pair.isEnabled()) return;
        if (view.binding != null && !ask("既に「" + view.binding.vehicleName + "」として登録されています。登録し直しますか？\n"
                + "今の登録の未送信 " + view.totals.unsent + " 件は、新しい登録では送信されず、このPCに残ります。")) return;
        String u = url.getText(), c = code.getText();
        code.setText("");
        work(pair, "登録しています…", () -> {
            String result = service.pair(u, c);
            // 下の小さな文だけでは失敗に気づけないので、結果は必ずダイアログでも知らせる
            boolean ok = result.startsWith(Enrollment.Status.OK.text);
            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(frame, ok ? result : "登録できませんでした。\n" + result, TITLE, ok ? JOptionPane.INFORMATION_MESSAGE : JOptionPane.WARNING_MESSAGE));
            return result;
        });
    }

    private void browse() {
        JFileChooser f = new JFileChooser(dir.getText());
        f.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (f.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) dir.setText(f.getSelectedFile().getPath());
    }

    private void launch() {
        String d = dir.getText().trim();
        boolean bound = view.binding != null;
        work(launch, "RomRaiderを起動しています…", () -> {
            String bad = Launcher.problem(new File(d));
            if (bad != null) return bad;
            if (!d.equals(service.config.romRaiderDir())) service.config.setRomRaiderDir(d);
            try { service.launcher.launch(); } catch (Launcher.Refused e) { return e.getMessage(); }
            return bound ? "RomRaiderを起動しました" : "RomRaiderを起動しました。登録するまでは記録されません";
        });
    }

    private void remote() {
        boolean on = remote.isSelected();
        if (on && !ask("有効にすると、Serverで承認された計測計画を自動で受け取り、\nRomRaiderの計測項目（最大20項目）を走行中でも切り替えます。\n"
                + "ECUへの書き込みは行いません。いつでもここで無効に戻せます。\n\n有効にしますか？")) { remote.setSelected(false); return; }
        try { service.config.setRemoteEnabled(on); message.setText(on ? "遠隔計測変更を有効にしました" : "遠隔計測変更を無効にしました"); }
        catch (IOException e) { message.setText("設定を保存できませんでした。今は無効ですが、次に開いたときにもう一度確認してください"); }
        refresh();
    }

    private void allow() {
        String id = view.ecuToAllow;
        if (id == null || !ask("今つながっているECU（ID " + id + "）は、これまでのECUと違います。\n同じ車両のECUを交換・書換した場合だけ許可してください。\n"
                + "別の車両の場合は「取消」を押し、その車両のコードで登録し直してください。")) return;
        work(allow, "保存しています…", () -> { service.allowEcu(id); return "ECU ID " + id + " を許可しました"; });
    }

    private void confirmUnknown() {
        String id = Labels.unknown(view);
        if (id == null || !ask("前回の遠隔計測変更は、適用できたか確認できていません。\nRomRaiderの計測項目を確認しましたか？")) return;
        work(confirm, "記録しています…", () -> { service.acknowledgeUnknown(id); return "確認済みにしました。Serverの管理者も結果を確定するまで、次の計画は届きません"; });
    }
}
