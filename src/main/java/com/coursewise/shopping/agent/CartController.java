package com.coursewise.shopping.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * C：协议购物车 4 端点（#14322~#14325），沿用 A 的 Bearer / API-Version 契约。
 *
 * <table>
 *   <tr><td>POST</td><td>/carts</td><td>创建（201，要求 Idempotency-Key）</td></tr>
 *   <tr><td>GET</td><td>/carts/{id}</td><td>检索（200；取消后 404 CART_NOT_FOUND）</td></tr>
 *   <tr><td>PUT</td><td>/carts/{id}</td><td>全量更新（200，整资源替换本身幂等，不要求 Idempotency-Key）</td></tr>
 *   <tr><td>POST</td><td>/carts/{id}/cancel</td><td>取消（200，要求 Idempotency-Key）</td></tr>
 * </table>
 */
@RestController
@RequestMapping(value = "/carts", produces = MediaType.APPLICATION_JSON_VALUE)
public class CartController {
    private final AgentAuthService auth;
    private final AgentVersions versions;
    private final AgentBaseUrl baseUrl;
    private final CartService cart;

    public CartController(AgentAuthService auth, AgentVersions versions, AgentBaseUrl baseUrl,
                          CartService cart) {
        this.auth = auth;
        this.versions = versions;
        this.baseUrl = baseUrl;
        this.cart = cart;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> create(HttpServletRequest request, @RequestBody(required = false) JsonNode body) {
        String caller = authorize(request);
        return response(cart.create(caller, key(request), body, baseUrl.resolve(request)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ObjectNode> retrieve(HttpServletRequest request, @PathVariable String id) {
        authorize(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(cart.retrieve(id, baseUrl.resolve(request)));
    }

    @PutMapping(value = "/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> update(HttpServletRequest request, @PathVariable String id,
                                             @RequestBody(required = false) JsonNode body) {
        authorize(request);
        return response(cart.update(id, body, baseUrl.resolve(request)));
    }

    @PostMapping(value = "/{id}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> cancel(HttpServletRequest request, @PathVariable String id,
                                             @RequestBody(required = false) JsonNode body) {
        String caller = authorize(request);
        return response(cart.cancel(caller, key(request), id, emptyObject(body), baseUrl.resolve(request)));
    }

    private String authorize(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        auth.requireAgent(authorization);
        versions.requireSupported(request.getHeader("API-Version"));
        return authorization.trim().substring(7).trim();
    }

    private String key(HttpServletRequest request) { return request.getHeader("Idempotency-Key"); }
    private JsonNode emptyObject(JsonNode body) { return body == null ? JsonNodeFactory.instance.objectNode() : body; }

    private ResponseEntity<ObjectNode> response(CartService.Result result) {
        var response = ResponseEntity.status(result.status()).cacheControl(CacheControl.noStore());
        if (result.replay()) response.header("Idempotent-Replayed", "true");
        if (result.status() == 201) response.header("Location", result.body().path("links").get(0).path("href").asText());
        return response.body(result.body());
    }
}
