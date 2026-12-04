package forge.game.telemetry;

import org.testng.annotations.Test;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import static org.testng.Assert.*;

public class TelemetryStorageShould {
    private static final String A="game-33aa94f9-807a-47e9-8662-4074390d1e96.json";
    private static final String B="game-11111111-2222-3333-4444-555555555555.json";
    @Test public void persistentPreference() throws Exception {
        Path dir=Files.createTempDirectory("telemetry-pref");
        TelemetryStorage first=new TelemetryStorage(dir.toFile());
        assertFalse(first.enabled());first.setEnabled(true);
        assertTrue(new TelemetryStorage(dir.toFile()).enabled());
        first.setEnabled(false);assertFalse(new TelemetryStorage(dir.toFile()).enabled());
    }
    @Test public void recoversOriginalJournalBytesAndZip() throws Exception {
        Path dir=Files.createTempDirectory("telemetry-recover");TelemetryStorage store=new TelemetryStorage(dir.toFile());
        Files.createDirectories(store.directory());
        byte[] original="{\"schema_version\":1,\"complete\":true,\"events\":[{\"event\":\"game_end\"}]}\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(store.directory().resolve(A),original);Files.write(store.directory().resolve(B),new byte[]{1,2,3});
        Files.writeString(store.directory().resolve(".telemetry-pending.tmp"),"unfinished");
        Files.writeString(store.directory().resolve("unrelated.json"),"ignore");
        assertEquals(store.list().size(),2);
        ByteArrayOutputStream one=new ByteArrayOutputStream();store.exportOne(A,one);assertTrue(Arrays.equals(one.toByteArray(),original));
        ByteArrayOutputStream all=new ByteArrayOutputStream();assertEquals(store.exportAll(all),2);
        Map<String,byte[]> contents=new HashMap<>();try(ZipInputStream in=new ZipInputStream(new ByteArrayInputStream(all.toByteArray()))){ZipEntry e;while((e=in.getNextEntry())!=null){contents.put(e.getName(),in.readAllBytes());}}
        assertEquals(contents.keySet(),Set.of(A,B));assertTrue(Arrays.equals(contents.get(A),original));
        assertTrue(Arrays.equals(contents.get(B),new byte[]{1,2,3}));assertTrue(Arrays.equals(Files.readAllBytes(store.directory().resolve(A)),original));
    }
    @Test public void rejectsTraversalAndSymlinks() throws Exception {
        Path dir=Files.createTempDirectory("telemetry-safe");TelemetryStorage store=new TelemetryStorage(dir.toFile());Files.createDirectories(store.directory());
        Path outside=Files.writeString(dir.resolve("private.txt"),"private");
        Files.createSymbolicLink(store.directory().resolve(A),outside);
        assertTrue(store.list().isEmpty());
        for(String name:List.of(A,"../private.txt","/tmp/private.txt")){
            try(InputStream ignored=store.open(name)){fail("Unexpected access: "+name);}catch(IOException expected){}
        }
    }
}
