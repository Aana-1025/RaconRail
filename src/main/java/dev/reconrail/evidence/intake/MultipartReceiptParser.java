package dev.reconrail.evidence.intake;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.regex.*;

/** Strict two-part streaming parser. It never owns authentication or caller filenames. */
final class MultipartReceiptParser {
    static final long FILE_LIMIT=10L*1024*1024, PAIR_LIMIT=20L*1024*1024, REQUEST_LIMIT=21L*1024*1024;
    private static final int HEADER_LIMIT=8192, BOUNDARY_LIMIT=200;
    private static final Pattern TYPE=Pattern.compile("^multipart/form-data(?:;\\s*boundary=(?:\\\"([^\\\"\\r\\n]{1,200})\\\"|([^;\\s\\r\\n]{1,200})))$",Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPOSITION=Pattern.compile("^form-data;\\s*name=\\\"(provider|application)\\\"(?:;\\s*filename=\\\"[^\\\"\\r\\n]{0,255}\\\")?$",Pattern.CASE_INSENSITIVE);
    record Part(Path path,long bytes,String sha256) {}
    record Pair(Part provider,Part application) {long bytes(){return provider.bytes()+application.bytes();}}
    @FunctionalInterface interface PartSink { OutputStream open(Path target) throws IOException; }

    Pair parse(InputStream body,String contentType,Path directory,PartSink sink) throws IOException {
        String boundary=boundary(contentType);byte[] first=("--"+boundary+"\r\n").getBytes(StandardCharsets.US_ASCII);
        var in=new LimitedInputStream(new BufferedInputStream(body,64*1024),REQUEST_LIMIT);
        expect(in,first);Map<String,Part> parts=new HashMap<>();boolean done=false;
        while(!done){
            Map<String,String> headers=headers(in);String disposition=headers.remove("content-disposition"),type=headers.remove("content-type");
            if(disposition==null||type==null||!headers.isEmpty()||!type.equalsIgnoreCase("application/json"))throw IntakeProblem.invalid();
            Matcher match=DISPOSITION.matcher(disposition);if(!match.matches())throw IntakeProblem.invalid();String role=match.group(1).toLowerCase(Locale.ROOT);
            if(parts.containsKey(role)||parts.size()>=2)throw IntakeProblem.invalid();
            Path target=directory.resolve(role+".json");MessageDigest digest=sha256();long bytes;
            try(var raw=sink.open(target);var out=new DigestOutputStream(new LimitedOutputStream(raw,FILE_LIMIT),digest)){
                bytes=copyUntil(in,out,("\r\n--"+boundary).getBytes(StandardCharsets.US_ASCII));
            } catch(RuntimeException|IOException error){Files.deleteIfExists(target);throw error;}
            if(bytes==0)throw IntakeProblem.invalid();parts.put(role,new Part(target,bytes,HexFormat.of().formatHex(digest.digest())));
            int a=in.read(),b=in.read();if(a=='-'&&b=='-'){done=true;int c=in.read();if(c=='\r'){if(in.read()!='\n')throw IntakeProblem.invalid();c=in.read();}if(c!=-1)throw IntakeProblem.invalid();}
            else if(a!='\r'||b!='\n')throw IntakeProblem.invalid();
        }
        if(!parts.keySet().equals(Set.of("provider","application")))throw IntakeProblem.invalid();
        Pair pair=new Pair(parts.get("provider"),parts.get("application"));if(pair.bytes()>PAIR_LIMIT)throw IntakeProblem.tooLarge();return pair;
    }

    private static String boundary(String value){
        if(value==null)throw IntakeProblem.invalid();Matcher m=TYPE.matcher(value.trim());if(!m.matches())throw IntakeProblem.invalid();String b=m.group(1)!=null?m.group(1):m.group(2);
        if(b.length()>BOUNDARY_LIMIT||b.startsWith(" ")||b.endsWith(" ")||!b.matches("[0-9A-Za-z'()+_,./:=? -]+"))throw IntakeProblem.invalid();return b;
    }
    private static Map<String,String> headers(InputStream in)throws IOException{
        Map<String,String> result=new LinkedHashMap<>();int used=0;
        while(true){String line=line(in,HEADER_LIMIT-used);used+=line.length()+2;if(line.isEmpty())return result;if(line.startsWith(" ")||line.startsWith("\t"))throw IntakeProblem.invalid();int colon=line.indexOf(':');if(colon<1)throw IntakeProblem.invalid();String name=line.substring(0,colon).toLowerCase(Locale.ROOT),value=line.substring(colon+1).trim();if(!name.matches("[a-z0-9-]+")||value.isEmpty()||result.putIfAbsent(name,value)!=null)throw IntakeProblem.invalid();}
    }
    private static String line(InputStream in,int remaining)throws IOException{
        if(remaining<2)throw IntakeProblem.invalid();ByteArrayOutputStream bytes=new ByteArrayOutputStream();int previous=-1;
        while(bytes.size()<remaining){int current=in.read();if(current<0)throw IntakeProblem.invalid();if(previous=='\r'&&current=='\n'){byte[] all=bytes.toByteArray();return new String(all,0,all.length-1,StandardCharsets.ISO_8859_1);}if(current=='\n'&&previous!='\r')throw IntakeProblem.invalid();bytes.write(current);previous=current;}throw IntakeProblem.invalid();
    }
    private static long copyUntil(InputStream in,OutputStream out,byte[] delimiter)throws IOException{
        byte[] pending=new byte[delimiter.length];int size=0;long written=0;
        while(true){int value=in.read();if(value<0)throw IntakeProblem.invalid();pending[size++]=(byte)value;
            while(size>0&&!prefix(pending,size,delimiter)){out.write(pending[0]);written++;System.arraycopy(pending,1,pending,0,--size);}
            if(size==delimiter.length){out.flush();return written;}
        }
    }
    private static boolean prefix(byte[] pending,int size,byte[] delimiter){if(size>delimiter.length)return false;for(int i=0;i<size;i++)if(pending[i]!=delimiter[i])return false;return true;}
    private static void expect(InputStream in,byte[] expected)throws IOException{for(byte b:expected)if(in.read()!=(b&255))throw IntakeProblem.invalid();}
    private static MessageDigest sha256(){try{return MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new IllegalStateException(impossible);}}

    private static final class LimitedInputStream extends FilterInputStream{
        private long remaining;LimitedInputStream(InputStream in,long limit){super(in);remaining=limit;}
        @Override public int read()throws IOException{if(remaining==0)throw IntakeProblem.tooLarge();int value=super.read();if(value>=0)remaining--;return value;}
        @Override public int read(byte[] b,int off,int len)throws IOException{if(remaining==0)throw IntakeProblem.tooLarge();int read=super.read(b,off,(int)Math.min(len,remaining));if(read>0)remaining-=read;return read;}
    }
    private static final class LimitedOutputStream extends FilterOutputStream{
        private long remaining;LimitedOutputStream(OutputStream out,long limit){super(out);remaining=limit;}
        @Override public void write(int b)throws IOException{if(remaining==0)throw IntakeProblem.tooLarge();out.write(b);remaining--;}
        @Override public void write(byte[] b,int off,int len)throws IOException{if(len>remaining)throw IntakeProblem.tooLarge();out.write(b,off,len);remaining-=len;}
    }
}
