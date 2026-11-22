package dev.reconrail.evidence.intake;

import dev.reconrail.access.AppPrincipal;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("auth") @RequestMapping("/api/v1/cases/{caseId}/inputs")
final class InputReviewController {
    private final InputReviewService inputs;InputReviewController(InputReviewService inputs){this.inputs=inputs;}
    @GetMapping(produces=MediaType.APPLICATION_JSON_VALUE) InputReviewService.Page<InputReviewService.InputView> list(Authentication auth,@PathVariable String caseId,@RequestParam(defaultValue="50")String pageSize,@RequestParam(required=false)String cursor){return inputs.list(principal(auth),id(caseId),size(pageSize),cursor);}
    @GetMapping(value="/{inputId}",produces=MediaType.APPLICATION_JSON_VALUE) InputReviewService.InputView detail(Authentication auth,@PathVariable String caseId,@PathVariable String inputId){return inputs.detail(principal(auth),id(caseId),id(inputId));}
    @GetMapping(value="/{inputId}/records",produces=MediaType.APPLICATION_JSON_VALUE) InputReviewService.Page<InputReviewService.RecordView> records(Authentication auth,@PathVariable String caseId,@PathVariable String inputId,@RequestParam(defaultValue="50")String pageSize,@RequestParam(required=false)String cursor){return inputs.records(principal(auth),id(caseId),id(inputId),size(pageSize),cursor);}
    private static int size(String value){if(!value.matches("[1-9][0-9]?"))throw IntakeProblem.invalid();return Integer.parseInt(value);}
    private static UUID id(String value){try{return UUID.fromString(value);}catch(IllegalArgumentException invalid){throw IntakeProblem.notFound();}}
    private static AppPrincipal principal(Authentication auth){if(auth==null||!(auth.getPrincipal() instanceof AppPrincipal principal))throw new IntakeProblem(401,"unauthenticated");return principal;}
}
