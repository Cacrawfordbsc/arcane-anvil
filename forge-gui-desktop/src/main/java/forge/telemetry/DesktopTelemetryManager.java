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
        JList<TelemetryStorage.Entry> list = new JList<>(model); list.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        panel.add(new JScrollPane(list), BorderLayout.CENTER);
        JButton refresh = new JButton("Refresh"), view = new JButton("Game details"), one = new JButton("Export JSON"), all = new JButton("Export all ZIP"), delete = new JButton("Delete selected…"), clear = new JButton("Clear all…"), close = new JButton("Close");
        JPanel buttons = new JPanel(new FlowLayout());
        for (JButton b : new JButton[]{refresh,view,one,all,delete,clear,close}) buttons.add(b);
        panel.add(buttons, BorderLayout.SOUTH);
        boolean[] busy = {false};
        Runnable controls = () -> {
            boolean ready = !busy[0], selected = list.getSelectedIndices().length > 0;
            refresh.setEnabled(ready); list.setEnabled(ready); close.setEnabled(ready);
            dialog.setDefaultCloseOperation(ready ? WindowConstants.DISPOSE_ON_CLOSE : WindowConstants.DO_NOTHING_ON_CLOSE);
            view.setEnabled(ready && list.getSelectedIndices().length == 1);
            one.setEnabled(view.isEnabled()); all.setEnabled(ready && !model.isEmpty());
            delete.setEnabled(ready && selected); clear.setEnabled(ready && !model.isEmpty());
        };
        java.util.function.Consumer<Boolean> setBusy = value -> {busy[0]=value;controls.run();};
        list.addListSelectionListener(e -> controls.run());
        Runnable load = () -> {
            if (busy[0]) return; setBusy.accept(true);
            new SwingWorker<List<TelemetryStorage.Entry>,Void>() {
                protected List<TelemetryStorage.Entry> doInBackground() throws Exception { return store.list(); }
                protected void done() { try { var found=get(); model.clear(); for (var entry:found) model.addElement(entry); status.setText(TelemetryStorage.historySummary(found)+" — "+store.directory()); if(!model.isEmpty()) list.setSelectedIndex(0); } catch(Exception ex){error(dialog,ex);} finally {setBusy.accept(false);} }
            }.execute();
        };
        refresh.addActionListener(e -> load.run()); close.addActionListener(e -> dialog.dispose());
        view.addActionListener(e -> { var item=list.getSelectedValue(); if(item==null||busy[0])return; setBusy.accept(true);
            new SwingWorker<String,Void>() {
                protected String doInBackground() throws Exception { return TelemetrySummary.describe(store,item.name); }
                protected void done(){try { JTextArea text=new JTextArea(get(),15,55);text.setEditable(false);JOptionPane.showMessageDialog(dialog,new JScrollPane(text),"Game details",JOptionPane.INFORMATION_MESSAGE); }catch(Exception ex){error(dialog,ex);}finally{setBusy.accept(false);} }
            }.execute();
        });
        one.addActionListener(e -> { var item=list.getSelectedValue(); if(item!=null&&!busy[0]) {setBusy.accept(true);export(dialog,store,item.name,false,()->setBusy.accept(false));} });
        all.addActionListener(e -> {if(!busy[0]){setBusy.accept(true);export(dialog,store,TelemetryStorage.zipName(),true,()->setBusy.accept(false));}});
        java.util.function.Consumer<List<TelemetryStorage.Entry>> remove = items -> {
            if(busy[0]||items.isEmpty())return;
            List<String> names=new java.util.ArrayList<>(); for(var item:items) names.add(item.name);
            if(JOptionPane.showConfirmDialog(dialog,"Permanently delete "+names.size()+" saved recording(s)?\nRecording settings and exported copies are unchanged.","Delete telemetry",JOptionPane.OK_CANCEL_OPTION,JOptionPane.WARNING_MESSAGE)!=JOptionPane.OK_OPTION)return;
            setBusy.accept(true);
            new SwingWorker<TelemetryStorage.DeletionResult,Void>() {
                protected TelemetryStorage.DeletionResult doInBackground() throws Exception{return store.deleteRecordings(names);}
                protected void done(){try{var result=get();JOptionPane.showMessageDialog(dialog,result.summary(),"Deletion result",result.failures.isEmpty()?JOptionPane.INFORMATION_MESSAGE:JOptionPane.WARNING_MESSAGE);}catch(Exception ex){error(dialog,ex);}finally{setBusy.accept(false);load.run();}}
            }.execute();
        };
        delete.addActionListener(e -> remove.accept(list.getSelectedValuesList()));
        clear.addActionListener(e -> remove.accept(java.util.Collections.list(model.elements())));
        dialog.setContentPane(panel); dialog.setSize(1020,450);dialog.setLocationRelativeTo(null); load.run();dialog.setVisible(true);
    }
    private static void export(JDialog parent,TelemetryStorage store,String name,boolean bulk,Runnable finished){
        JFileChooser chooser=new JFileChooser();chooser.setSelectedFile(new File(name));
        if(chooser.showSaveDialog(parent)!=JFileChooser.APPROVE_OPTION){finished.run();return;}
        Path target=chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        if(Files.exists(target,LinkOption.NOFOLLOW_LINKS)){JOptionPane.showMessageDialog(parent,"Choose a new filename; existing files are never overwritten.");finished.run();return;}
        new SwingWorker<Path,Void>(){
            protected Path doInBackground() throws Exception {
                Path tmp=Files.createTempFile(target.getParent(),".forge-export-",".tmp");
                try { try(OutputStream out=Files.newOutputStream(tmp)){if(bulk)store.exportAll(out);else store.exportOne(name,out);} Files.move(tmp,target);return target; }finally{Files.deleteIfExists(tmp);}
            }
            protected void done(){try{JOptionPane.showMessageDialog(parent,"Export saved to:\n"+get());}catch(Exception ex){error(parent,ex);} finally {finished.run();} }
        }.execute();
    }
    private static void error(Component parent,Exception ex){JOptionPane.showMessageDialog(parent,ex.toString(),"Telemetry error",JOptionPane.ERROR_MESSAGE);}
}
