package forge.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import forge.game.telemetry.TelemetryStorage;
import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.UUID;

/** Only staged telemetry copies can be shared. No access to live data or arbitrary paths. */
public final class TelemetryExportProvider extends ContentProvider {
    static File root(android.content.Context context) { return new File(context.getCacheDir(), "fork-telemetry-share"); }
    static String authority(android.content.Context context) { return context.getPackageName() + ".telemetryexport"; }
    static File resolve(android.content.Context context, String token, String name) throws IOException {
        try { if (!UUID.fromString(token).toString().equals(token)) throw new IllegalArgumentException(); }
        catch (RuntimeException e) { throw new IOException("Invalid export token"); }
        if (!TelemetryStorage.isExportName(name)) throw new IOException("Invalid export name");
        File root = root(context).getCanonicalFile(); File dir = new File(root, token); File file = new File(dir, name);
        if (!file.getCanonicalFile().equals(file.getAbsoluteFile()) || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw new IOException("Export unavailable");
        return file;
    }
    static Uri uri(android.content.Context context, File file) {
        return new Uri.Builder().scheme("content").authority(authority(context)).appendPath(file.getParentFile().getName()).appendPath(file.getName()).build();
    }
    private File get(Uri uri) throws FileNotFoundException {
        List<String> p = uri.getPathSegments();
        if (!"content".equals(uri.getScheme()) || !authority(getContext()).equals(uri.getAuthority()) || p.size()!=2) throw new FileNotFoundException("Invalid export URI");
        try { return resolve(getContext(),p.get(0),p.get(1)); }
        catch(IOException e){ throw new FileNotFoundException("Export unavailable"); }
    }
    @Override public boolean onCreate(){return true;}
    @Override public String getType(Uri uri){try{return get(uri).getName().endsWith(".zip")?"application/zip":"application/json";}catch(FileNotFoundException e){return null;}}
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {
        if(!"r".equals(mode))throw new FileNotFoundException("Read only");
        return ParcelFileDescriptor.open(get(uri),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri,String[] projection,String selection,String[] args,String order){
        try {
            File file=get(uri); String[] cols=projection==null?new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE}:projection;
            MatrixCursor cursor=new MatrixCursor(cols); Object[] values=new Object[cols.length];
            for(int i=0;i<cols.length;i++) { if(OpenableColumns.DISPLAY_NAME.equals(cols[i])) values[i]=file.getName(); else if(OpenableColumns.SIZE.equals(cols[i])) values[i]=file.length(); }
            cursor.addRow(values);return cursor;
        } catch(FileNotFoundException e){return null;}
    }
    @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException("Read only");}
    @Override public int update(Uri uri,ContentValues values,String where,String[] args){throw new UnsupportedOperationException("Read only");}
    @Override public int delete(Uri uri,String where,String[] args){throw new UnsupportedOperationException("Read only");}
}
