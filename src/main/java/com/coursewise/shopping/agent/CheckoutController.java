package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** B：创建、更新、检索、完成、取消结算，沿用 A 的 Bearer 与 API-Version 契约。 */
@RestController
@RequestMapping(value = "/checkout_sessions", produces = MediaType.APPLICATION_JSON_VALUE)
public class CheckoutController {
    private final AgentAuthService auth;
    private final AgentVersions versions;
    private final AgentBaseUrl baseUrl;
    private final CheckoutService checkout;

    public CheckoutController(AgentAuthService auth, AgentVersions versions, AgentBaseUrl baseUrl,
                              CheckoutService checkout) {
        this.auth = auth;
        this.versions = versions;
        this.baseUrl = baseUrl;
        this.checkout = checkout;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> create(HttpServletRequest request, @RequestBody(required = false) JsonNode body) {
        String caller = authorize(request);
        return response(checkout.create(caller, key(request), body, baseUrl.resolve(request)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ObjectNode> retrieve(HttpServletRequest request, @PathVariable String id) {
        authorize(request);
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(checkout.retrieve(id, baseUrl.resolve(request)));
    }

    @PostMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> update(HttpServletRequest request, @PathVariable String id,
                                            @RequestBody(required = false) JsonNode body) {
        String caller = authorize(request);
        return response(checkout.update(caller, key(request), id, body, baseUrl.resolve(request)));
    }

    @PostMapping("/{id}/complete")
    public ResponseEntity<ObjectNode> complete(HttpServletRequest request, @PathVariable String id,
                                              @RequestBody(required = false) JsonNode body) {
        String caller = authorize(request);
        return response(checkout.complete(caller, key(request), id, emptyObject(body), baseUrl.resolve(request)));
    }

    @PostMapping("/{id}/cancel")
    public ResponseEntity<ObjectNode> cancel(HttpServletRequest request, @PathVariable String id,
                                            @RequestBody(required = false) JsonNode body) {
        String caller = authorize(request);
        return response(checkout.cancel(caller, key(request), id, emptyObject(body), baseUrl.resolve(request)));
    }

    private String authorize(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        auth.requireAgent(authorization);
        versions.requireSupported(request.getHeader("API-Version"));
        return authorization.trim().substring(7).trim();
    }

    private String key(HttpServletRequest request) { return request.getHeader("Idempotency-Key"); }
    private JsonNode emptyObject(JsonNode body) { return body == null ? JsonNodeFactory.instance.objectNode() : body; }

    private ResponseEntity<ObjectNode> response(CheckoutService.Result result) {
        var response = ResponseEntity.status(result.status()).cacheControl(org.springframework.http.CacheControl.noStore());
        if (result.replay()) response.header("Idempotent-Replayed", "true");
        if (result.status() == 201) response.header("Location", result.body().path("links").get(0).path("href").asText());
        return response.body(result.body());
    }
}
