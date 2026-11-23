package dev.reconrail.investigations.run;

import static org.junit.jupiter.api.Assertions.*;import java.nio.file.*;import org.junit.jupiter.api.Test;

class RunJsonTest {
    @Test void acceptsApprovedExampleAndPreservesUnknownDeclarations()throws Exception{var request=RunJson.start(Files.readAllBytes(Path.of("docs/04-apis-integrations/examples/start-run.json")));assertEquals("stripe-card-order-v1",request.rulesVersion());assertEquals("60000000",request.config().get("graceUs"));assertTrue(request.referenceSupplied());}
    @Test void rejectsUnknownFieldsAndImplicitFlowDefaults(){String base="{\"inputVersionId\":\"00000000-0000-4000-8000-000000000003\",\"inputDigests\":{\"provider\":\""+"0".repeat(64)+"\",\"application\":\""+"1".repeat(64)+"\"},\"reviewDigest\":\""+"2".repeat(64)+"\",\"rulesVersion\":\"stripe-card-order-v1\",\"currencyVersion\":\"rr-currency-v1\",\"normalizerVersion\":\"stripe-card-order-normalizer-v1\",\"config\":{\"flowDeclarations\":{\"oneTime\":null}}}";assertThrows(RunProblem.class,()->RunJson.start(base.getBytes(java.nio.charset.StandardCharsets.UTF_8)));assertThrows(RunProblem.class,()->RunJson.start((base.substring(0,base.length()-1)+",\"secret\":true}").getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
}
