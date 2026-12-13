package forge.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.*;
import forge.game.telemetry.ForkTelemetry;
import forge.game.telemetry.TelemetryStorage;
import forge.telemetry.TelemetrySummary;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Native screen, only opened explicitly from Forge Settings. */
public final class TelemetryManagerActivity extends Activity {
    private static final int SAVE = 27103;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private TelemetryStorage store;
    private File userDir;
    private TextView status;
    private ListView list;
    private CheckBox enabled;
    private Button refresh, exportAll, shareAll, deleteSelected, clearAll;
    private File pending;
    private boolean busy;
    private List<TelemetryStorage.Entry> entries = Collections.emptyList();
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        String path=getIntent().getStringExtra("userDir");
        if(path==null){finish();return;}
        userDir=new File(path);store=new TelemetryStorage(userDir);
        if(state!=null && state.getString("token")!=null)try{pending=TelemetryExportProvider.resolve(this,state.getString("token"),state.getString("name"));}catch(IOException ignored){}
        LinearLayout content=new LinearLayout(this);content.setOrientation(LinearLayout.VERTICAL);
        int pad=(int)(16*getResources().getDisplayMetrics().density);
        content.setPadding(pad,pad,pad,pad);
        // Keep controls clear of system bars on Android 15+.
        content.setOnApplyWindowInsetsListener((v,insets)->{
            v.setPadding(pad+insets.getSystemWindowInsetLeft(),pad+insets.getSystemWindowInsetTop(),pad+insets.getSystemWindowInsetRight(),pad+insets.getSystemWindowInsetBottom());return insets;
        });
        TextView title=new TextView(this);title.setText("Telemetry Manager");title.setTextSize(24);content.addView(title);
        enabled=new CheckBox(this);enabled.setText("Record offline games (remember setting)");enabled.setChecked(store.enabled());content.addView(enabled);
        enabled.setOnClickListener(v->{try{ForkTelemetry.setPersistentEnabled(userDir,enabled.isChecked());}catch(Exception e){enabled.setChecked(store.enabled());error(e);}});
        TextView warning=new TextView(this);warning.setText("Completed games only. Exports include opponents’ hidden hands. Do not enable during network play.");content.addView(warning);
        status=new TextView(this);content.addView(status);
        list=new ListView(this);content.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        list.setOnItemClickListener((p,v,pos,id)->{if(!busy && pos<entries.size())actions(entries.get(pos));});
        refresh=button("Refresh history",v->load());content.addView(refresh);
        exportAll=button("Export all as ZIP",v->confirmExport(null,false));content.addView(exportAll);
        shareAll=button("Share all as ZIP",v->confirmExport(null,true));content.addView(shareAll);
        deleteSelected=button("Delete selected recordings…",v->chooseDeletion());content.addView(deleteSelected);
        clearAll=button("Clear all telemetry…",v->confirmDeletion(new ArrayList<>(entries)));content.addView(clearAll);
        content.addView(button("Back to Forge",v->finish()));setContentView(content);content.requestApplyInsets();
        if(pending!=null){setBusy(true);status.setText("Waiting for save location…");}else load();
    }
    private Button button(String label,View.OnClickListener callback){Button b=new Button(this);b.setText(label);b.setAllCaps(false);b.setOnClickListener(callback);return b;}
    private void setBusy(boolean value){busy=value;refresh.setEnabled(!value);exportAll.setEnabled(!value);shareAll.setEnabled(!value);deleteSelected.setEnabled(!value&&!entries.isEmpty());clearAll.setEnabled(!value&&!entries.isEmpty());list.setEnabled(!value);}
    private void load(){
        if(busy)return;setBusy(true);status.setText("Loading recordings…");
        worker.execute(()->{try{
            List<TelemetryStorage.Entry> found=store.list();
            runOnUiThread(()->{if(isFinishing()||isDestroyed())return;entries=found;list.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_list_item_1,found));status.setText(TelemetryStorage.historySummary(found)+" — newest first");setBusy(false);});
        }catch(Exception e){failed(e);}});
    }
    private void actions(TelemetryStorage.Entry item){new AlertDialog.Builder(this).setTitle(item.name).setItems(new String[]{"Game details","Export JSON","Share JSON","Delete recording…"},(d,i)->{if(i==0)details(item);else if(i==3)confirmDeletion(Collections.singletonList(item));else confirmExport(item.name,i==2);}).setNegativeButton("Cancel",null).show();}
    private void chooseDeletion(){
        if(busy||entries.isEmpty())return;
        List<TelemetryStorage.Entry> snapshot=new ArrayList<>(entries);
        String[] labels=new String[snapshot.size()];boolean[] selected=new boolean[snapshot.size()];
        for(int i=0;i<labels.length;i++)labels[i]=snapshot.get(i).toString();
        new AlertDialog.Builder(this).setTitle("Select recordings to delete")
            .setMultiChoiceItems(labels,selected,(d,i,checked)->selected[i]=checked)
            .setNegativeButton("Cancel",null).setPositiveButton("Continue",(d,w)->{
                List<TelemetryStorage.Entry> items=new ArrayList<>();
                for(int i=0;i<selected.length;i++)if(selected[i])items.add(snapshot.get(i));
                confirmDeletion(items);
            }).show();
    }
    private void confirmDeletion(List<TelemetryStorage.Entry> items){
        if(busy||items.isEmpty())return;
        List<String> names=new ArrayList<>();for(TelemetryStorage.Entry item:items)names.add(item.name);
        new AlertDialog.Builder(this).setTitle("Permanently delete telemetry?")
            .setMessage("Delete "+names.size()+" saved recording(s)? This cannot be undone. Recording settings and previously exported copies are unchanged.")
            .setNegativeButton("Cancel",null).setPositiveButton("Delete",(d,w)->deleteRecordings(names)).show();
    }
    private void deleteRecordings(List<String> names){
        if(busy)return;setBusy(true);status.setText("Deleting recordings…");
        worker.execute(()->{
            String message;
            try{message=store.deleteRecordings(names).summary();}
            catch(Exception e){message="Deletion could not be completed: "+e;}
            String result=message;
            runOnUiThread(()->{if(isFinishing()||isDestroyed())return;setBusy(false);load();
                new AlertDialog.Builder(this).setTitle("Deletion result").setMessage(result).setPositiveButton("OK",null).show();});
        });
    }
    private void details(TelemetryStorage.Entry item){setBusy(true);worker.execute(()->{try{String text=TelemetrySummary.describe(store,item.name);runOnUiThread(()->{if(isFinishing()||isDestroyed())return;setBusy(false);new AlertDialog.Builder(this).setTitle("Game details").setMessage(text).setPositiveButton("OK",null).show();});}catch(Exception e){failed(e);}});}
    private void confirmExport(String name,boolean share){
        if(busy)return;
        new AlertDialog.Builder(this).setTitle(share?"Share telemetry?":"Export telemetry?")
            .setMessage("The file contains hidden hands and player/deck names. Only share it with recipients you trust. Original recordings remain unchanged.")
            .setNegativeButton("Cancel",null).setPositiveButton(share?"Share":"Export",(d,w)->stage(name,share)).show();
    }
    private void stage(String name,boolean share){
        setBusy(true);status.setText("Preparing export…");
        worker.execute(()->{File file=null;try{
            File root=TelemetryExportProvider.root(this);Files.createDirectories(root.toPath());pruneStaged(root);
            File folder=new File(root,UUID.randomUUID().toString());Files.createDirectory(folder.toPath());
            file=new File(folder,name==null?TelemetryStorage.zipName():name);
            try(OutputStream out=Files.newOutputStream(file.toPath(),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){if(name==null)store.exportAll(out);else store.exportOne(name,out);}
            File staged=file;runOnUiThread(()->{if(isFinishing()||isDestroyed())return;try{if(share)send(staged);else chooseDestination(staged);}catch(Exception e){pending=null;discard(staged);setBusy(false);error(e);}});
        }catch(Exception e){if(file!=null)discard(file);failed(e);}});
    }
    private String mime(File file){return file.getName().endsWith(".zip")?"application/zip":"application/json";}
    private void send(File file){
        Uri uri=TelemetryExportProvider.uri(this,file);
        Intent send=new Intent(Intent.ACTION_SEND);send.setType(mime(file));send.putExtra(Intent.EXTRA_STREAM,uri);
        send.setClipData(ClipData.newUri(getContentResolver(),file.getName(),uri));send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser=Intent.createChooser(send,"Share Forge telemetry");chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);startActivity(chooser);
        status.setText("Share sheet opened. Original recordings retained.");setBusy(false);
    }
    private void chooseDestination(File file){
        pending=file;Intent intent=new Intent(Intent.ACTION_CREATE_DOCUMENT);intent.addCategory(Intent.CATEGORY_OPENABLE);intent.setType(mime(file));intent.putExtra(Intent.EXTRA_TITLE,file.getName());
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);startActivityForResult(intent,SAVE);status.setText("Choose where to save the export…");
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);if(request!=SAVE)return;
        File file=pending;pending=null;
        if(result!=RESULT_OK||data==null||data.getData()==null){if(file!=null)discard(file);setBusy(false);status.setText("Export cancelled; original retained.");return;}
        if(file==null){setBusy(false);error(new IOException("Staged export no longer available; retry export"));return;}
        Uri uri=data.getData();status.setText("Saving export…");
        worker.execute(()->{try{
            try(InputStream in=new FileInputStream(file);OutputStream out=getContentResolver().openOutputStream(uri,"w")){if(out==null)throw new IOException("Cannot open chosen destination");TelemetryStorage.copy(in,out);}
            discard(file);runOnUiThread(()->{if(isFinishing()||isDestroyed())return;setBusy(false);status.setText("Saved successfully. Original retained.");new AlertDialog.Builder(this).setTitle("Export saved").setMessage(file.getName()+"\nSaved to your chosen location.").setPositiveButton("OK",null).show();});
        }catch(Exception e){failed(new IOException("Save failed; destination may be incomplete. Original retained. "+e,e));}});
    }
    // Cache copies only, never journal files. Keep shares for a week so delayed consumers can read them.
    private static void pruneStaged(File root){
        File[] dirs=root.listFiles(); if(dirs==null)return;
        long cutoff=System.currentTimeMillis()-7L*24*60*60*1000;
        for(File dir:dirs){
            try {
                if(!UUID.fromString(dir.getName()).toString().equals(dir.getName()) || !Files.isDirectory(dir.toPath(),LinkOption.NOFOLLOW_LINKS))continue;
                File[] children=dir.listFiles();if(children==null)continue;
                for(File child:children)if(TelemetryStorage.isExportName(child.getName())&&Files.isRegularFile(child.toPath(),LinkOption.NOFOLLOW_LINKS)&&child.lastModified()<cutoff)Files.deleteIfExists(child.toPath());
                String[] remaining=dir.list();if(remaining!=null&&remaining.length==0)Files.deleteIfExists(dir.toPath());
            }catch(IOException|IllegalArgumentException ignored){}
        }
    }
    private static void discard(File file){try{Files.deleteIfExists(file.toPath());Files.deleteIfExists(file.getParentFile().toPath());}catch(IOException ignored){}}
    private void failed(Exception e){runOnUiThread(()->{if(isFinishing()||isDestroyed())return;setBusy(false);status.setText("Operation failed; originals retained.");error(e);});}
    private void error(Exception e){if(!isFinishing()&&!isDestroyed())new AlertDialog.Builder(this).setTitle("Telemetry error").setMessage(e.toString()).setPositiveButton("OK",null).show();}
    @Override protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out);if(pending!=null){out.putString("token",pending.getParentFile().getName());out.putString("name",pending.getName());}}
    @Override protected void onDestroy(){worker.shutdown();super.onDestroy();}
}
