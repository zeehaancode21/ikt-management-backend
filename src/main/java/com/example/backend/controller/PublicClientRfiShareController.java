package com.example.backend.controller;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.backend.dto.PublicRfiShareDto;
import com.example.backend.entity.ApiResponse;
import com.example.backend.service.PublicRfiShareService;

/**
 * PUBLIC, READ-ONLY endpoint: the RFIs that go with a PROJECT share link.
 *
 *   GET /public/share/{token}/rfis
 *
 * {token} is the SAME token as GET /public/share/{token} (the project overview), i.e. the token in the
 * client portal address  /client=TOKEN . One link therefore opens both the project overview and the RFI
 * register, and revoking / expiring that link stops both.
 *
 *   CLIENT-scope link  -> client-visible RFIs of every project of that client (limited to the link's year)
 *   PROJECT-scope link -> client-visible RFIs of that one project
 *
 * The old, separate RFI links (GET /public/share/rfi/{token}) are untouched and keep working.
 *
 * The path is under /public/share/, which is already open in SecurityConfig (permitAll + CORS for any
 * origin) and skipped by JwtFilter, so nothing needs to change there. GET only; no write endpoint exists.
 *
 * Errors come from PublicRfiShareService as ResponseStatusException: 404 (unknown token / project gone),
 * 410 (revoked / expired), 429 (too many first-time lookups right now).
 *
 * Same efficiency model as the other public endpoints: in-memory snapshot + ETag, so an unchanged page
 * is answered with an empty 304 and no database work.
 */
@RestController
@RequestMapping("/public/share")
public class PublicClientRfiShareController {

    private final PublicRfiShareService service;

    public PublicClientRfiShareController(PublicRfiShareService service) {
        this.service = service;
    }

    @GetMapping("/{token}/rfis")
    public ResponseEntity<ApiResponse<PublicRfiShareDto>> get(
            @PathVariable("token") String token,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {

        PublicRfiShareService.Snapshot snapshot = service.getForProjectLink(token);
        CacheControl cacheControl = CacheControl.noCache().cachePrivate();

        if (etagMatches(ifNoneMatch, snapshot.etag())) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .cacheControl(cacheControl)
                    .eTag(snapshot.etag())
                    .header("X-Robots-Tag", "noindex, nofollow")
                    .header("Referrer-Policy", "no-referrer")
                    .build();
        }

        return ResponseEntity.ok()
                .cacheControl(cacheControl)
                .eTag(snapshot.etag())
                .header("X-Robots-Tag", "noindex, nofollow")
                .header("Referrer-Policy", "no-referrer")
                .body(ApiResponse.success(snapshot.dto()));
    }

    /** True if the browser's If-None-Match already contains our ETag (weak tags and lists tolerated). */
    private static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        if (ifNoneMatch.trim().equals("*")) {
            return true;
        }
        for (String candidate : ifNoneMatch.split(",")) {
            String c = candidate.trim();
            if (c.startsWith("W/")) {
                c = c.substring(2);
            }
            if (c.equals(etag)) {
                return true;
            }
        }
        return false;
    }
}