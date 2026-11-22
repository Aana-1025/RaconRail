package dev.reconrail.evidence.intake;

import dev.reconrail.access.AppPrincipal;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("auth")
@RequestMapping("/api/v1/cases/{caseId}/intakes")
final class IntakeController {
    private final IntakeService intakes;
    IntakeController(IntakeService intakes){this.intakes=intakes;}

    @PostMapping(consumes=MediaType.MULTIPART_FORM_DATA_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<IntakeService.View> receive(Authentication authentication,@PathVariable String caseId,
        @RequestHeader(value="Command-Key",required=false)String key,
        @RequestHeader(value="X-RR-Provider-SHA256",required=false)String providerDigest,
        @RequestHeader(value="X-RR-Application-SHA256",required=false)String applicationDigest,
        HttpServletRequest request)throws IOException{
        UUID id=parse(caseId);long length=request.getContentLengthLong();var receipt=intakes.receive(principal(authentication),id,key,providerDigest,applicationDigest,request.getContentType(),request.getHeader("Content-Encoding"),length<0?null:length,request.getInputStream());String location="/api/v1/cases/"+id+"/intakes/"+receipt.view().id();return ResponseEntity.status(receipt.replay()?200:202).location(URI.create(location)).body(receipt.view());
    }

    @GetMapping(value="/{intakeId}",produces=MediaType.APPLICATION_JSON_VALUE)
    IntakeService.View detail(Authentication authentication,@PathVariable String caseId,@PathVariable String intakeId){return intakes.detail(principal(authentication),parse(caseId),parse(intakeId));}
    private static UUID parse(String value){try{return UUID.fromString(value);}catch(IllegalArgumentException error){throw IntakeProblem.notFound();}}
    private static AppPrincipal principal(Authentication authentication){if(authentication==null||!(authentication.getPrincipal() instanceof AppPrincipal principal))throw new IntakeProblem(401,"unauthenticated");return principal;}
}

@RestControllerAdvice(assignableTypes={IntakeController.class,InputReviewController.class})
@Profile("auth")
final class IntakeProblems {
    private static final Map<String,String> TITLES=Map.ofEntries(Map.entry("invalid_intake","Invalid evidence receipt"),Map.entry("intake_too_large","Evidence receipt too large"),Map.entry("intake_capacity_reached","Evidence intake is busy"),Map.entry("dependency_unavailable","Service unavailable"),Map.entry("not_found","Resource unavailable"),Map.entry("idempotency_conflict","Command conflict"),Map.entry("unauthenticated","Authentication required"),Map.entry("invalid_cursor","Invalid cursor"));
    @ExceptionHandler(IntakeProblem.class) ResponseEntity<Map<String,Object>> intake(IntakeProblem problem){return response(problem.status(),problem.code());}
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class) ResponseEntity<Map<String,Object>> media(){return response(415,"invalid_intake");}
    @ExceptionHandler(Exception.class) ResponseEntity<Map<String,Object>> unexpected(){return response(500,"internal_error");}
    private static ResponseEntity<Map<String,Object>> response(int status,String code){UUID id=UUID.randomUUID();String title=TITLES.getOrDefault(code,"Request failed");Map<String,Object> body=new LinkedHashMap<>();body.put("type","urn:reconrail:problem:"+code);body.put("title",title);body.put("status",status);body.put("detail",title+".");body.put("instance","urn:uuid:"+id);body.put("code",code);body.put("requestId",id.toString());return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);}
}
