package forge.telemetry;

import forge.game.telemetry.ForkTelemetry;
import forge.game.telemetry.TelemetryStorage;
import javax.swing.*;
import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.util.List;

public final class DesktopTelemetryManager {
    private DesktopTelemetryManager() { }
    public static void open(File userDir) {
        TelemetryStorage store = new TelemetryStorage(userDir);
        JDialog dialog = new JDialog((Frame)null, "Telemetry Manager", true);
        dialog.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        JPanel panel = new JPanel(new BorderLayout(8,8));
        panel.setBorder(BorderFactory.createEmptyBorder(10,10,10,10));
        JCheckBox enabled = new JCheckBox("Record offline games (remember setting)", store.enabled());
        enabled.addActionListener(e -> {
            try { ForkTelemetry.setPersistentEnabled(userDir, enabled.isSelected()); }
            catch (IOException | RuntimeException ex) { enabled.setSelected(store.enabled()); error(dialog, ex); }
        });
        JPanel header = new JPanel(new GridLayout(0,1)); header.add(enabled);
        header.add(new JLabel("Completed games only; exports include opponents' hidden hands."));
        JLabel status = new JLabel("Loading…"); header.add(status); panel.add(header, BorderLayout.NORTH);
        DefaultListModel<TelemetryStorage.Entry> model = new DefaultListModel<>();
        JList<TelemetryStorage.Entry> list = new JList<>(model); list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        panel.add(new JScrollPane(list), BorderLayout.CENTER);
        JButton refresh = new JButton("Refresh"), view = new JButton("Game details"), one = new JButton("Export JSON"), all = new JButton("Export all ZIP"), close = new JButton("Close");
        JPanel buttons = new JPanel(new FlowLayout());
        for (JButton b : new JButton[]{refresh,view,one,all,close}) buttons.add(b);
        panel.add(buttons, BorderLayout.SOUTH);
        Runnable load = () -> new SwingWorker<List<TelemetryStorage.Entry>,Void>() {
            protected List<TelemetryStorage.Entry> doInBackground() throws Exception { return store.list(); }
            protected void done() { try { model.clear(); for (var entry:get()) model.addElement(entry); status.setText(model.size()+" recording(s) — "+store.directory()); if(!model.isEmpty()) list.setSelectedIndex(0); } catch(Exception ex){error(dialog,ex);} }
        }.execute();
        refresh.addActionListener(e -> load.run()); close.addActionListener(e -> dialog.dispose());
        view.addActionListener(e -> { var item=list.getSelectedValue(); if(item==null)return;
            new SwingWorker<String,Void>() {
                protected String doInBackground() throws Exception { return TelemetrySummary.describe(store,item.name); }
                protected void done(){try { JTextArea text=new JTextArea(get(),15,55);text.setEditable(false);JOptionPane.showMessageDialog(dialog,new JScrollPane(text),"Game details",JOptionPane.INFORMATION_MESSAGE); }catch(Exception ex){error(dialog,ex);} }
            }.execute();
        });
        one.addActionListener(e -> { var item=list.getSelectedValue(); if(item!=null) export(dialog,store,item.name,false); });
        all.addActionListener(e -> export(dialog,store,TelemetryStorage.zipName(),true));
        dialog.setContentPane(panel); dialog.setSize(850,450);dialog.setLocationRelativeTo(null); load.run();dialog.setVisible(true);
    }
    private static void export(JDialog parent,TelemetryStorage store,String name,boolean bulk){
        JFileChooser chooser=new JFileChooser();chooser.setSelectedFile(new File(name));
        if(chooser.showSaveDialog(parent)!=JFileChooser.APPROVE_OPTION)return;
        Path target=chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){JOptionPane.showMessageDialog(parent,"Choose a new filename; existing files are never overwritten.");return;}
        new SwingWorker<Path,Void>(){
            protected Path doInBackground() throws Exception {
                Path tmp=Files.createTempFile(target.getParent(),".forge-export-",".tmp");
                try { try(OutputStream out=Files.newOutputStream(tmp)){if(bulk)store.exportAll(out);else store.exportOne(name,out);} Files.move(tmp,target);return target; }finally{Files.deleteIfExists(tmp);}
            }
            protected void done(){try{JOptionPane.showMessageDialog(parent,"Export saved to:\n"+get());}catch(Exception ex){error(parent,ex);} }
        }.execute();
    }
    private static void error(Component parent,Exception ex){JOptionPane.showMessageDialog(parent,ex.toString(),"Telemetry error",JOptionPane.ERROR_MESSAGE);}
}
