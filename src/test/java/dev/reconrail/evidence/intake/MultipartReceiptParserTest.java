package dev.reconrail.evidence.intake;

import static org.junit.jupiter.api.Assertions.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class MultipartReceiptParserTest {
    @TempDir Path root;
    @Test void streamsExactlyTwoNamedJsonParts()throws Exception{
        byte[] provider="{\"role\":\"provider\"}".getBytes(StandardCharsets.UTF_8),application="{\"role\":\"application\"}".getBytes(StandardCharsets.UTF_8);String boundary="rr-boundary-01";
        var pair=new MultipartReceiptParser().parse(new ByteArrayInputStream(body(boundary,List.of(part("provider","p.json",provider),part("application","a.json",application)))),"multipart/form-data; boundary="+boundary,root);
        assertArrayEquals(provider,Files.readAllBytes(pair.provider().path()));assertArrayEquals(application,Files.readAllBytes(pair.application().path()));assertEquals(provider.length+application.length,pair.bytes());assertEquals(64,pair.provider().sha256().length());
    }
    @Test void rejectsDuplicateThirdCompressedAndMalformedFraming(){
        String b="rr-boundary-02";byte[] one="{}".getBytes(StandardCharsets.UTF_8);
        Path duplicate=mkdir("duplicate"),third=mkdir("third"),framing=mkdir("framing");
        assertThrows(IntakeProblem.class,()->new MultipartReceiptParser().parse(new ByteArrayInputStream(body(b,List.of(part("provider","p",one),part("provider","p2",one)))),"multipart/form-data; boundary="+b,duplicate));
        assertThrows(IntakeProblem.class,()->new MultipartReceiptParser().parse(new ByteArrayInputStream(body(b,List.of(part("provider","p",one),part("application","a",one),part("provider","x",one)))),"multipart/form-data; boundary="+b,third));
        assertThrows(IntakeProblem.class,()->new MultipartReceiptParser().parse(new ByteArrayInputStream(new byte[0]),"multipart/form-data; boundary=bad\r\nvalue",framing));
    }
    @Test void serializerIsFixedBinaryAndRejectsUnknownData(){
        var serializer=new ValidationTaskSerializer();var work=new IntakeWork(1,UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),7,11);byte[] encoded=serializer.serialize(work);assertEquals(65,encoded.length);assertEquals(work,serializer.deserialize(IntakeWork.class,encoded));assertThrows(IllegalArgumentException.class,()->serializer.serialize("unsafe"));assertThrows(IllegalArgumentException.class,()->serializer.deserialize(IntakeWork.class,new byte[2]));
    }
    private static byte[] body(String boundary,List<byte[]> parts)throws IOException{var out=new ByteArrayOutputStream();for(int i=0;i<parts.size();i++){out.write((i==0?"--":"\r\n--").getBytes(StandardCharsets.US_ASCII));out.write(boundary.getBytes(StandardCharsets.US_ASCII));out.write("\r\n".getBytes(StandardCharsets.US_ASCII));out.write(parts.get(i));}out.write(("\r\n--"+boundary+"--\r\n").getBytes(StandardCharsets.US_ASCII));return out.toByteArray();}
    private static byte[] part(String name,String filename,byte[] value)throws IOException{var out=new ByteArrayOutputStream();out.write(("Content-Disposition: form-data; name=\""+name+"\"; filename=\""+filename+"\"\r\nContent-Type: application/json\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));out.write(value);return out.toByteArray();}
    private Path mkdir(String name){try{return Files.createDirectory(root.resolve(name));}catch(IOException error){throw new UncheckedIOException(error);}}
}
