package dev.reconrail.evidence.intake;

import dev.reconrail.lifecycle.AuthorityProbe;
import dev.reconrail.lifecycle.AuthorityScope;
import dev.reconrail.lifecycle.IoGate;
import java.io.*;
import java.time.Duration;
import java.nio.file.*;
import java.util.*;

final class StagingStore {
    record Stored(MultipartReceiptParser.Pair pair,UUID handle) {}
    private final Path root;private final long freeFloor;private final MultipartReceiptParser parser=new MultipartReceiptParser();
    private static final int CHUNK_BYTES=64*1024;
    private static final long IO_BUDGET=Duration.ofSeconds(1).toNanos();
    private final IoGate gate;
    private final AuthorityProbe authority;
    StagingStore(Path configured,long freeFloor,IoGate gate,AuthorityProbe authority){
        this.gate=gate;this.authority=authority;
        try{root=configured.toAbsolutePath().normalize();Files.createDirectories(root);if(Files.isSymbolicLink(root)||!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))throw new IOException();this.freeFloor=freeFloor;}
        catch(IOException error){throw new IllegalStateException("INVALID_INTAKE_STAGING",error);}
    }
    Stored receive(AuthorityScope scope,UUID handle,InputStream body,String contentType){
        Path directory=path(handle);try{
            if(Files.getFileStore(root).getUsableSpace()<freeFloor+MultipartReceiptParser.PAIR_LIMIT)throw IntakeProblem.unavailable();
            write(scope,()->Files.createDirectory(directory));
            return new Stored(parser.parse(body,contentType,directory,target->open(scope,target)),handle);
        }
        catch(IntakeProblem problem){throw problem;}catch(IOException error){throw IntakeProblem.unavailable();}
    }
    private OutputStream open(AuthorityScope scope,Path target)throws IOException{
        OutputStream file=write(scope,()->Files.newOutputStream(target,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE));
        // The parser may pause for network input. Only writing a bounded file chunk holds the gate.
        return new BufferedOutputStream(new OutputStream(){
            @Override public void write(int value)throws IOException{write(new byte[]{(byte)value},0,1);}
            @Override public void write(byte[] bytes,int offset,int length)throws IOException{
                for(int i=0;i<length;){
                    int start=offset+i, size=Math.min(CHUNK_BYTES,length-i);
                    StagingStore.this.write(scope,()->{file.write(bytes,start,size);return null;});
                    i+=size;
                }
            }
            @Override public void close()throws IOException{file.close();}
        },CHUNK_BYTES);
    }
    private <T> T write(AuthorityScope scope,IoGate.CheckedSupplier<T> action)throws IOException{
        try{
            return gate.callShared(scope,IoGate.ORDINARY_WAIT,()->{
                authority.requireCurrent(scope);
                long start=System.nanoTime();
                T result=action.get();
                if(System.nanoTime()-start>IO_BUDGET){
                    if(result instanceof OutputStream stream)stream.close();
                    throw new IOException("STAGING_IO_BUDGET_EXCEEDED");
                }
                return result;
            });
        }catch(IOException failure){throw failure;}
        catch(InterruptedException interrupted){
            Thread.currentThread().interrupt();
            throw new IOException("STAGING_WRITE_INTERRUPTED",interrupted);
        }catch(Exception failure){throw new IOException("STAGING_WRITE_DENIED",failure);}
    }
    byte[] read(UUID handle,String role){
        Path file=path(handle).resolve(role+".json");try{if(Files.isSymbolicLink(file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException();long size=Files.size(file);if(size<1||size>MultipartReceiptParser.FILE_LIMIT)throw new IOException();return Files.readAllBytes(file);}
        catch(IOException error){throw new IllegalStateException("STAGING_UNAVAILABLE",error);}
    }
    boolean delete(UUID handle){
        Path directory=path(handle);try{
            if(!Files.readAttributes(directory,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS).isDirectory())return false;
            for(String role:List.of("provider","application"))Files.deleteIfExists(directory.resolve(role+".json"));
            Files.deleteIfExists(directory);
            return true;
        }
        catch(NoSuchFileException absent){return Files.notExists(directory,LinkOption.NOFOLLOW_LINKS);}
        catch(IOException error){return false;}
    }
    private Path path(UUID handle){Path value=root.resolve(handle.toString()).normalize();if(!value.getParent().equals(root))throw new IllegalStateException("INVALID_STAGING_HANDLE");return value;}
}
