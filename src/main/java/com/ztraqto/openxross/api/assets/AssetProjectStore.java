package com.ztraqto.openxross.api.assets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.ztraqto.openxross.core.plugin.BatonPaths;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.Objects;

/** Atomic, revision-checked local project storage. The storage directory must be trusted. */
public final class AssetProjectStore {
    private final Path root;
    public AssetProjectStore(Path root) throws IOException {
        this.root=Objects.requireNonNull(root).toAbsolutePath().normalize();BatonPaths.requireNoLinks(this.root);Files.createDirectories(this.root);BatonPaths.requireNoLinks(this.root);
    }
    private Path file(String id) throws IOException {CommonAssets.id(id);Path p=root.resolve(id+".json");BatonPaths.requireNoLinks(p);return p;}
    public ObjectNode load(String id) throws IOException {
        Path p=file(id);byte[] bytes;
        try(InputStream in=Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS)){bytes=in.readNBytes(CommonAssets.MAX_BYTES+1);}
        ObjectNode value=CommonAssets.parse(bytes);if(!value.path("projectId").asText().equals(id))throw new IOException("Project identity mismatch");return value;
    }
    /** null means create-only. Existing files require a newer snapshot and the expected disk revision. */
    public void save(JsonNode project,Long expectedStoredRevision) throws IOException {
        project=project.deepCopy();CommonAssets.structure(project);String id=project.path("projectId").asText();Path destination=file(id);Path lock=fileLock(id);
        try(FileChannel channel=FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);FileLock held=tryLock(channel)){
            if(held==null)throw new IOException("Project is locked");
            boolean exists=Files.exists(destination,LinkOption.NOFOLLOW_LINKS);
            if(expectedStoredRevision==null){if(exists)throw new IOException("Project already exists");}
            else {
                if(!exists||load(id).path("revision").asLong()!=expectedStoredRevision)throw new IOException("Stored revision conflict");
                if(expectedStoredRevision>=CommonAssets.MAX_REVISION||project.path("revision").asLong()<=expectedStoredRevision)throw new IOException("Snapshot is not newer than stored revision");
            }
            Path temp=Files.createTempFile(root,"."+id+"-",".tmp");
            try{
                byte[] bytes=project.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                try(FileChannel out=FileChannel.open(temp,StandardOpenOption.WRITE,StandardOpenOption.TRUNCATE_EXISTING,LinkOption.NOFOLLOW_LINKS)){ByteBuffer data=ByteBuffer.wrap(bytes);while(data.hasRemaining())out.write(data);out.force(true);}
                BatonPaths.requireNoLinks(destination);Files.move(temp,destination,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            }finally{Files.deleteIfExists(temp);}
        }
    }
    private Path fileLock(String id)throws IOException{Path p=root.resolve("."+id+".lock");BatonPaths.requireNoLinks(p);return p;}
    private static FileLock tryLock(FileChannel channel)throws IOException{try{return channel.tryLock();}catch(OverlappingFileLockException busy){return null;}}
}
