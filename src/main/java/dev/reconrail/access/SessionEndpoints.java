package dev.reconrail.access;

import dev.reconrail.lifecycle.IndependentDeletionJournal;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.LinkedHashMap;
import java.time.Clock;

@RestController
@Profile("auth")
class SessionEndpoints {
    private final ObjectProvider<IndependentDeletionJournal> deletion;
    private final Clock clock;
    SessionEndpoints(ObjectProvider<IndependentDeletionJournal> deletion, Clock clock) { this.deletion = deletion; this.clock = clock; }
    @GetMapping("/api/csrf") Map<String,String> csrf(CsrfToken token){return Map.of("token",token.getToken(),"headerName",token.getHeaderName());}
    @GetMapping("/api/session") Map<String,Object> session(Authentication authentication,HttpServletRequest request){
        var p=(AppPrincipal)authentication.getPrincipal();
        var model=new LinkedHashMap<String,Object>(Map.of("accountId",p.accountId().toString(),"workspaceId",p.workspaceId().toString(),"sessionGeneration",Long.toString(p.generation()),"expiresAt",(p.originalLogin().plusSeconds(28800).isBefore(p.lastActivity().plusSeconds(1800))?p.originalLogin().plusSeconds(28800):p.lastActivity().plusSeconds(1800)).toString(),"capabilities",deletion.getIfAvailable()==null?java.util.List.of():java.util.List.of("DELETE_CASE","CLOSE_ACCOUNT")));
        var session=request.getSession(false);
        if(session!=null && session.getAttribute(ClosureConfirmation.ATTRIBUTE) instanceof ClosureConfirmation proof
            && proof.current(p,clock.instant())) model.put("closureConfirmation",proof.secret());
        return model;
    }
}
