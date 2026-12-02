package dev.reconrail.access;

import jakarta.servlet.http.*;
import org.springframework.security.oauth2.client.web.AuthorizationRequestRepository;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.core.context.SecurityContextHolder;
import java.time.*;
import java.util.*;

/** Single-use browser-bound states, at most two pending requests and five-minute expiry. */
public final class BoundedAuthorizationRequests implements AuthorizationRequestRepository<OAuth2AuthorizationRequest> {
    static final String CLOSURE_ID = "rr_closure_id";
    static final String CLOSURE_ACCOUNT = "rr_closure_account";
    static final String CLOSURE_GENERATION = "rr_closure_generation";
    static final String CLOSURE_KEY = "rr_closure_key";
    static final String CLOSURE_CALLBACK = "rr.verifiedClosureCallback";
    static final Set<String> ALLOWED_ATTRIBUTES = Set.of("registration_id","nonce","code_verifier",
        CLOSURE_ID,CLOSURE_ACCOUNT,CLOSURE_GENERATION,CLOSURE_KEY);
    private final Clock clock;
    public BoundedAuthorizationRequests(Clock clock){this.clock=clock;}
    @Override public OAuth2AuthorizationRequest loadAuthorizationRequest(HttpServletRequest request){
        var session=request.getSession(false);if(session==null)return null;PendingLogins pending=(PendingLogins)session.getAttribute(SessionAttributeCodec.PENDING);if(pending==null)return null;
        String state=request.getParameter("state");if(state==null||state.length()>512)return null;
        for(var entry:pending.requests())if(entry.request().getState().equals(state)&&!clock.instant().isBefore(entry.createdAt())&&clock.instant().isBefore(entry.createdAt().plusSeconds(300)))return entry.request();return null;
    }
    @Override public void saveAuthorizationRequest(OAuth2AuthorizationRequest value,HttpServletRequest request,HttpServletResponse response){
        if(value==null){removeAuthorizationRequest(request,response);return;}
        HttpSession session=request.getSession();PendingLogins existing=(PendingLogins)session.getAttribute(SessionAttributeCodec.PENDING);List<PendingLogins.Entry> entries=new ArrayList<>();
        if(existing!=null)for(var e:existing.requests())if(live(e)&&!(closure(value)&&closure(e.request())))entries.add(e);
        if(entries.size()>=2)throw new IllegalStateException("LOGIN_TRANSACTION_CAP");entries.add(new PendingLogins.Entry(value,clock.instant()));session.setAttribute(SessionAttributeCodec.PENDING,new PendingLogins(entries));
    }
    @Override public OAuth2AuthorizationRequest removeAuthorizationRequest(HttpServletRequest request,HttpServletResponse response){
        var match=loadAuthorizationRequest(request);if(match==null)return null;var session=request.getSession(false);PendingLogins pending=(PendingLogins)session.getAttribute(SessionAttributeCodec.PENDING);
        var remaining=pending.requests().stream().filter(e->!e.request().getState().equals(match.getState())).toList();if(remaining.isEmpty())session.removeAttribute(SessionAttributeCodec.PENDING);else session.setAttribute(SessionAttributeCodec.PENDING,new PendingLogins(remaining));
        if (closure(match)) {
            var authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication == null || !(authentication.getPrincipal() instanceof AppPrincipal principal)
                || !owned(match, principal)) return null;
            pending.requests().stream().filter(e -> e.request().getState().equals(match.getState())).findFirst()
                .ifPresent(e -> request.setAttribute(CLOSURE_CALLBACK, e));
        }
        return match;
    }

    OAuth2AuthorizationRequest closureRequest(HttpServletRequest request, AppPrincipal principal) {
        var session = request.getSession(false);
        if (session == null || !(session.getAttribute(SessionAttributeCodec.PENDING) instanceof PendingLogins pending)) return null;
        return pending.requests().stream().filter(e -> live(e) && closure(e.request()) && owned(e.request(), principal))
            .map(PendingLogins.Entry::request).findFirst().orElse(null);
    }

    private boolean live(PendingLogins.Entry entry) {
        var now = clock.instant();
        return !now.isBefore(entry.createdAt()) && now.isBefore(entry.createdAt().plusSeconds(300));
    }

    static boolean owned(OAuth2AuthorizationRequest request, AppPrincipal principal) {
        return principal.accountId().toString().equals(request.getAttribute(CLOSURE_ACCOUNT))
            && Long.toString(principal.generation()).equals(request.getAttribute(CLOSURE_GENERATION));
    }

    private static boolean closure(OAuth2AuthorizationRequest request) {
        return request.getAttributes().containsKey(CLOSURE_ID);
    }
}
