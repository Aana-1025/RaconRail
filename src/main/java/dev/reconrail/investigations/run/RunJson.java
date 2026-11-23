package dev.reconrail.investigations.run;

import dev.reconrail.evidence.codec.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

final class RunJson {
    record Start(UUID inputVersionId,Map<String,Object> inputDigests,String reviewDigest,String rulesVersion,
                 String currencyVersion,String normalizerVersion,Map<String,Object> config,Instant referenceAt,boolean referenceSupplied) {}
    private static final Set<String> ROOT=Set.of("inputVersionId","inputDigests","reviewDigest","rulesVersion","currencyVersion","normalizerVersion","config","referenceAt");
    private static final Set<String> FLOWS=Set.of("oneTime","fullOriginal","automaticCapture","noAdjustments","noSubscription","noConnect","noSplit");
    private RunJson(){}
    static Start start(byte[] bytes){
        try{
            if(bytes==null||bytes.length==0||bytes.length>65536)throw RunProblem.malformed();
            Map<String,Object> root=StrictJson.object(StrictJson.parse(bytes));fields(root,ROOT);
            for(String name:List.of("inputVersionId","inputDigests","reviewDigest","rulesVersion","currencyVersion","normalizerVersion","config"))if(!root.containsKey(name))throw RunProblem.invalid();
            UUID input=uuid(root.get("inputVersionId"));Map<String,Object> digests=StrictJson.object(root.get("inputDigests"));
            if(!digests.keySet().equals(Set.of("provider","application")))throw RunProblem.invalid();digest(digests.get("provider"));digest(digests.get("application"));
            String review=digest(root.get("reviewDigest"));String rules=fixed(root.get("rulesVersion"),"stripe-card-order-v1");
            String currency=fixed(root.get("currencyVersion"),"rr-currency-v1");String normalizer=fixed(root.get("normalizerVersion"),"stripe-card-order-normalizer-v1");
            Map<String,Object> config=config(root.get("config"));boolean supplied=root.containsKey("referenceAt");Instant reference=supplied?StrictJson.instant(root.get("referenceAt")):null;
            return new Start(input,digests,review,rules,currency,normalizer,config,reference,supplied);
        }catch(RunProblem problem){throw problem;}catch(RuntimeException invalid){throw RunProblem.invalid();}
    }
    private static Map<String,Object> config(Object value){Map<String,Object> config=StrictJson.object(value);fields(config,Set.of("graceUs","freshnessLimitUs","flowDeclarations"));if(!config.containsKey("flowDeclarations"))throw RunProblem.invalid();
        for(String name:List.of("graceUs","freshnessLimitUs"))if(config.containsKey(name)&&config.get(name)!=null){String number=text(config.get(name));if(!number.matches("0|[1-9][0-9]{0,18}"))throw RunProblem.invalid();try{Long.parseLong(number);}catch(NumberFormatException e){throw RunProblem.invalid();}}
        Map<String,Object> flows=StrictJson.object(config.get("flowDeclarations"));if(!flows.keySet().equals(FLOWS))throw RunProblem.invalid();for(Object flow:flows.values())if(flow!=null&&!(flow instanceof Boolean))throw RunProblem.invalid();
        CanonicalCodec.checkLayout("RunConfig",config);return config;
    }
    static String json(Object value){if(value==null)return "null";if(value instanceof Boolean b)return b.toString();if(value instanceof String s){StringBuilder out=new StringBuilder("\"");for(char c:s.toCharArray())switch(c){case '\"'->out.append("\\\"");case '\\'->out.append("\\\\");case '\b'->out.append("\\b");case '\f'->out.append("\\f");case '\n'->out.append("\\n");case '\r'->out.append("\\r");case '\t'->out.append("\\t");default->{if(c<32)out.append(String.format(Locale.ROOT,"\\u%04x",(int)c));else out.append(c);}}return out.append('\"').toString();}if(value instanceof Map<?,?> raw){@SuppressWarnings("unchecked") Map<String,Object> map=(Map<String,Object>)raw;List<String> keys=new ArrayList<>(map.keySet());keys.sort((a,b)->Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8)));List<String> pairs=new ArrayList<>();for(String key:keys)pairs.add(json(key)+":"+json(map.get(key)));return "{"+String.join(",",pairs)+"}";}throw RunProblem.invalid();}
    private static UUID uuid(Object value){try{return UUID.fromString(text(value));}catch(IllegalArgumentException e){throw RunProblem.invalid();}}
    private static String digest(Object value){String s=text(value);if(!s.matches("[0-9a-f]{64}"))throw RunProblem.invalid();return s;}
    private static String fixed(Object value,String expected){String s=text(value);if(!expected.equals(s))throw RunProblem.invalid();return s;}
    private static String text(Object value){if(!(value instanceof String s))throw RunProblem.invalid();return s;}
    private static void fields(Map<String,Object> value,Set<String> allowed){if(!allowed.containsAll(value.keySet()))throw RunProblem.invalid();}
}
