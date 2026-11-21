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

    @GetMapping(value="/commands/{action}/{key}",produces=MediaType.APPLICATION_JSON_VALUE)
    CaseService.Command command(Authentication authentication,@PathVariable String action,@PathVariable String key){return cases.command(principal(authentication),action,key);}

    private static AppPrincipal principal(Authentication authentication){if(authentication==null||!(authentication.getPrincipal() instanceof AppPrincipal principal))throw new CaseProblem(401,"unauthenticated");return principal;}
}

@RestControllerAdvice(assignableTypes=CaseController.class)
@Profile("auth")
final class CaseProblems {
    private static final Map<String,String> TITLES=Map.of(
        "invalid_request","Invalid request","not_found","Resource unavailable","idempotency_conflict","Command conflict",
        "invalid_cursor","Invalid cursor","quota_exceeded","Workspace quota exceeded","dependency_unavailable","Service unavailable","unauthenticated","Authentication required");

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
