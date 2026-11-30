package dev.reconrail.investigations.run;

import dev.reconrail.access.AppPrincipal;import jakarta.servlet.http.HttpServletRequest;import java.net.URI;import java.util.*;import org.springframework.context.annotation.Profile;import org.springframework.http.*;import org.springframework.security.core.Authentication;import org.springframework.web.bind.annotation.*;

@RestController @Profile("auth") @RequestMapping("/api/v1/cases/{caseId}/runs")
final class RunController {
    private final RunService runs;
    private final FindingService findings;
    RunController(RunService runs, FindingService findings) {
        this.runs = runs;
        this.findings = findings;
    }
    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<RunService.View> start(Authentication auth,@PathVariable String caseId,@RequestHeader(value="Command-Key",required=false)String key,@RequestBody byte[] body){UUID c=id(caseId);var result=runs.start(principal(auth),c,key,RunJson.start(body));return ResponseEntity.status(result.replay()?200:202).location(URI.create("/api/v1/cases/"+c+"/runs/"+result.view().id())).body(result.view());}
    @GetMapping(produces=MediaType.APPLICATION_JSON_VALUE)RunService.Page list(Authentication auth,@PathVariable String caseId,@RequestParam(defaultValue="20")String pageSize,@RequestParam(required=false)String cursor){if(!pageSize.matches("[1-9][0-9]?"))throw RunProblem.malformed();return runs.list(principal(auth),id(caseId),Integer.parseInt(pageSize),cursor);}
    @GetMapping(value="/{runId}",produces=MediaType.APPLICATION_JSON_VALUE)RunService.View detail(Authentication auth,@PathVariable String caseId,@PathVariable String runId){return runs.detail(principal(auth),id(caseId),id(runId));}
    @GetMapping(value = "/{runId}/findings", produces = MediaType.APPLICATION_JSON_VALUE)
    FindingService.Page findings(Authentication auth, @PathVariable String caseId, @PathVariable String runId,
                                 @RequestParam org.springframework.util.MultiValueMap<String, String> parameters) {
        return findings.list(principal(auth), canonicalId(caseId), canonicalId(runId), parameters);
    }

    @GetMapping(value = "/{runId}/findings/{findingId}", produces = MediaType.APPLICATION_JSON_VALUE)
    FindingService.Detail finding(Authentication auth, @PathVariable String caseId, @PathVariable String runId,
                                  @PathVariable String findingId) {
        return findings.detail(principal(auth), canonicalId(caseId), canonicalId(runId), canonicalId(findingId));
    }

    private static UUID canonicalId(String value) {
        UUID id = id(value);
        if (!id.toString().equals(value)) throw RunProblem.notFound();
        return id;
    }
    private static UUID id(String value){try{return UUID.fromString(value);}catch(IllegalArgumentException e){throw RunProblem.notFound();}}
    private static AppPrincipal principal(Authentication auth){if(auth==null||!(auth.getPrincipal() instanceof AppPrincipal p))throw new RunProblem(401,"unauthenticated");return p;}
}

@RestControllerAdvice(assignableTypes=RunController.class) @Profile("auth")
final class RunProblems {
    private static final Map<String,String>TITLES=Map.ofEntries(Map.entry("invalid_request","Invalid request"),Map.entry("not_found","Resource unavailable"),Map.entry("idempotency_conflict","Command conflict"),Map.entry("run_already_active","Analysis already active"),Map.entry("analysis_capacity_reached","Analysis capacity reached"),Map.entry("analysis_deadline_exhausted","Analysis deadline exhausted"),Map.entry("quota_exceeded","Workspace quota exceeded"),Map.entry("dependency_unavailable","Service unavailable"),Map.entry("invalid_cursor","Invalid cursor"),Map.entry("unauthenticated","Authentication required"),Map.entry("result_not_published","Result not published"));
    @ExceptionHandler(RunProblem.class)ResponseEntity<Map<String,Object>> problem(RunProblem p){return response(p.status(),p.code());}
    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)ResponseEntity<Map<String,Object>> media(){return response(415,"invalid_request");}
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)ResponseEntity<Map<String,Object>> unreadable(){return response(400,"invalid_request");}
    @ExceptionHandler(Exception.class)ResponseEntity<Map<String,Object>> unexpected(Exception e){return response(500,"internal_error");}
    private static ResponseEntity<Map<String,Object>> response(int status,String code){UUID request=UUID.randomUUID();String title=TITLES.getOrDefault(code,"Request failed");Map<String,Object> body=new LinkedHashMap<>();body.put("type","urn:reconrail:problem:"+code);body.put("title",title);body.put("status",status);body.put("detail",title+".");body.put("instance","urn:uuid:"+request);body.put("code",code);body.put("requestId",request.toString());return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);}
}
