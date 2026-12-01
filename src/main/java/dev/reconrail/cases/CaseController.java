package dev.reconrail.cases;

import dev.reconrail.access.AppPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.*;
import org.springframework.context.annotation.Profile;
import org.springframework.http.*;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Profile("auth")
@RequestMapping("/api/v1")
final class CaseController {
    private final CaseService cases;
    CaseController(CaseService cases){this.cases=cases;}

    @PostMapping(value="/cases",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CaseService.View> create(Authentication authentication,@RequestHeader(value="Command-Key",required=false) String key,@RequestBody byte[] body){
        var result=cases.create(principal(authentication),key,CaseJson.create(body));var view=result.view();
        return ResponseEntity.status(result.replay()?200:201).location(URI.create("/api/v1/cases/"+view.id())).eTag(view.etag()).body(view);
    }

    @GetMapping(value="/cases",produces=MediaType.APPLICATION_JSON_VALUE)
    CaseService.Page list(Authentication authentication,@RequestParam(defaultValue="ACTIVE") String state,@RequestParam(defaultValue="50") String pageSize,@RequestParam(required=false) String cursor){
        if(!pageSize.matches("[1-9][0-9]?"))throw CaseProblem.malformed();int size=Integer.parseInt(pageSize);return cases.list(principal(authentication),state,size,cursor);
    }

    @GetMapping(value="/cases/{caseId}",produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CaseService.View> detail(Authentication authentication,@PathVariable String caseId){
        try{var view=cases.detail(principal(authentication),UUID.fromString(caseId));return ResponseEntity.ok().eTag(view.etag()).body(view);}
        catch(IllegalArgumentException invalid){throw CaseProblem.notFound();}
    }

    @PatchMapping(value="/cases/{caseId}", consumes=MediaType.APPLICATION_JSON_VALUE, produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> patch(Authentication authentication, @PathVariable String caseId,
                            @RequestHeader(value="Command-Key", required=false) String key,
                            HttpServletRequest request, @RequestBody(required=false) byte[] body) {
        var principal = principal(authentication);
        UUID id;
        try {
            id = UUID.fromString(caseId);
            if (!id.toString().equals(caseId)) throw CaseProblem.notFound();
        } catch (IllegalArgumentException invalid) {
            throw CaseProblem.notFound();
        }
        var tags = Collections.list(request.getHeaders(HttpHeaders.IF_MATCH));
        var result = cases.patch(principal, id, key, tags, body);
        if (result.replay()) return ResponseEntity.ok().body(new CaseService.Command("COMMITTED", "CASE", caseId));
        return ResponseEntity.ok().eTag(result.view().etag()).body(result.view());
    }

    @GetMapping(value="/commands/{action}/{key}",produces=MediaType.APPLICATION_JSON_VALUE)
    CaseService.Command command(Authentication authentication,@PathVariable String action,@PathVariable String key){return cases.command(principal(authentication),action,key);}

    @GetMapping(value="/workspace/usage", produces=MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CaseService.Usage> usage(Authentication authentication, HttpServletRequest request) {
        var principal = principal(authentication);
        if (!request.getParameterMap().isEmpty()) throw CaseProblem.malformed();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cases.usage(principal));
    }

    private static AppPrincipal principal(Authentication authentication){if(authentication==null||!(authentication.getPrincipal() instanceof AppPrincipal principal))throw new CaseProblem(401,"unauthenticated");return principal;}
}

@RestControllerAdvice(assignableTypes=CaseController.class)
@Profile("auth")
final class CaseProblems {
    private static final Map<String,String> TITLES=Map.ofEntries(
        Map.entry("invalid_request","Invalid request"),Map.entry("not_found","Resource unavailable"),
        Map.entry("idempotency_conflict","Command conflict"),Map.entry("invalid_cursor","Invalid cursor"),
        Map.entry("quota_exceeded","Workspace quota exceeded"),Map.entry("dependency_unavailable","Service unavailable"),
        Map.entry("unauthenticated","Authentication required"),Map.entry("precondition_required","Reload the case and send its current revision"),
        Map.entry("stale_resource","Case revision has changed"),Map.entry("case_not_active","Case is archived"),
        Map.entry("busy","Case has pending or running work"));

    @ExceptionHandler(CaseProblem.class)
    ResponseEntity<Map<String,Object>> problem(CaseProblem problem,HttpServletRequest request){return response(problem.status(),problem.code());}

    @ExceptionHandler(org.springframework.web.HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Map<String,Object>> media(){return response(415,"invalid_request");}

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    ResponseEntity<Map<String,Object>> unreadable(){return response(400,"invalid_request");}

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String,Object>> unexpected(Exception error){return response(500,"internal_error");}

    private static ResponseEntity<Map<String,Object>> response(int status,String code){
        UUID requestId=UUID.randomUUID();String title=TITLES.getOrDefault(code,"Request failed");
        Map<String,Object> body=new LinkedHashMap<>();body.put("type","urn:reconrail:problem:"+code);body.put("title",title);body.put("status",status);body.put("detail",title+".");body.put("instance","urn:uuid:"+requestId);body.put("code",code);body.put("requestId",requestId.toString());
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }
}
