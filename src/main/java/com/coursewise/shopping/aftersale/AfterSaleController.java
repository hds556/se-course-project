package com.coursewise.shopping.aftersale;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

import static com.coursewise.shopping.aftersale.AfterSaleRequest.Resolution;

@RestController
class AfterSaleController {
    private static final String CUSTOMER = "/api/after-sales";
    private static final String SELLER = "/api/admin/after-sales";
    private final AfterSaleService service;

    AfterSaleController(AfterSaleService service) {
        this.service = service;
    }

    @PostMapping(value = CUSTOMER, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ObjectNode apply(@CookieValue(name = "customer_session", required = false) String session,
                     @RequestParam long orderId, @RequestParam long orderItemId,
                     @RequestParam(required = false) String title,
                     @RequestParam(required = false) String description,
                     @RequestParam(required = false) List<MultipartFile> images) {
        return service.apply(session, orderId, orderItemId, title, description, images);
    }

    @GetMapping(CUSTOMER)
    ObjectNode customerList(@CookieValue(name = "customer_session", required = false) String session) {
        return service.customerList(session);
    }

    @PostMapping(CUSTOMER + "/{id}/cancel")
    ObjectNode cancel(@CookieValue(name = "customer_session", required = false) String session,
                      @PathVariable long id) {
        return service.cancel(session, id);
    }

    @GetMapping(SELLER)
    ObjectNode sellerList(@CookieValue(name = "seller_session", required = false) String session) {
        return service.sellerList(session);
    }

    @PostMapping(SELLER + "/{id}/refund")
    ObjectNode refund(@CookieValue(name = "seller_session", required = false) String session,
                      @PathVariable long id) {
        return service.resolve(session, id, Resolution.refund);
    }

    @PostMapping(SELLER + "/{id}/receive-return")
    ObjectNode receiveReturn(@CookieValue(name = "seller_session", required = false) String session,
                             @PathVariable long id) {
        return service.resolve(session, id, Resolution.return_refund);
    }

    @PostMapping(SELLER + "/{id}/complete")
    ObjectNode complete(@CookieValue(name = "seller_session", required = false) String session,
                        @PathVariable long id) {
        return service.resolve(session, id, Resolution.exchange);
    }

    @GetMapping(CUSTOMER + "/{id}/images/{index}")
    ResponseEntity<byte[]> customerImage(@CookieValue(name = "customer_session", required = false) String session,
                                         @PathVariable long id, @PathVariable int index) {
        return image(service.customerImage(session, id, index));
    }

    @GetMapping(SELLER + "/{id}/images/{index}")
    ResponseEntity<byte[]> sellerImage(@CookieValue(name = "seller_session", required = false) String session,
                                       @PathVariable long id, @PathVariable int index) {
        return image(service.sellerImage(session, id, index));
    }

    private ResponseEntity<byte[]> image(AfterSaleImages.Attachment attachment) {
        return ResponseEntity.ok().contentType(attachment.type()).cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff").body(attachment.bytes());
    }
}
