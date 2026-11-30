package dev.reconrail.platform;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** Only known shell routes forward to HTML. API and unknown paths never do. */
@Controller
public class PublicShellController {
    @GetMapping({"/", "/guide", "/example", "/sign-in", "/cases", "/cases/new", "/cases/{caseId}",
            "/cases/{caseId}/runs/{runId}", "/cases/{caseId}/runs/{runId}/findings",
            "/cases/{caseId}/runs/{runId}/findings/{findingId}", "/account", "/closure-status"})
    public String shell() {
        return "forward:/index.html";
    }
}
