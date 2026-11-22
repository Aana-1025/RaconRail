package dev.reconrail.evidence.intake;

import java.io.*;
import java.nio.file.*;
import java.util.*;

final class StagingStore {
    record Stored(MultipartReceiptParser.Pair pair,UUID handle) {}
    private final Path root;private final long freeFloor;private final MultipartReceiptParser parser=new MultipartReceiptParser();
    StagingStore(Path configured,long freeFloor){
        try{root=configured.toAbsolutePath().normalize();Files.createDirectories(root);if(Files.isSymbolicLink(root)||!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))throw new IOException();this.freeFloor=freeFloor;}
        catch(IOException error){throw new IllegalStateException("INVALID_INTAKE_STAGING",error);}
    }
    Stored receive(UUID handle,InputStream body,String contentType){
        Path directory=path(handle);try{if(Files.getFileStore(root).getUsableSpace()<freeFloor+MultipartReceiptParser.PAIR_LIMIT)throw IntakeProblem.unavailable();Files.createDirectory(directory);return new Stored(parser.parse(body,contentType,directory),handle);}
        catch(IntakeProblem problem){throw problem;}catch(IOException error){throw IntakeProblem.unavailable();}
    }
    byte[] read(UUID handle,String role){
        Path file=path(handle).resolve(role+".json");try{if(Files.isSymbolicLink(file)||!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException();long size=Files.size(file);if(size<1||size>MultipartReceiptParser.FILE_LIMIT)throw new IOException();return Files.readAllBytes(file);}
        catch(IOException error){throw new IllegalStateException("STAGING_UNAVAILABLE",error);}
    }
    boolean delete(UUID handle){
        Path directory=path(handle);try{for(String role:List.of("provider","application"))Files.deleteIfExists(directory.resolve(role+".json"));Files.deleteIfExists(directory);return !Files.exists(directory,LinkOption.NOFOLLOW_LINKS);}
        catch(IOException error){return false;}
    }
    private Path path(UUID handle){Path value=root.resolve(handle.toString()).normalize();if(!value.getParent().equals(root))throw new IllegalStateException("INVALID_STAGING_HANDLE");return value;}
}
