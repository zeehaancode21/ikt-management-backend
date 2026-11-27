package com.example.backend.security;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;

import com.example.backend.repository.UserRepository;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Module gate for RFI: "may this person use the RFI module, and may they change anything?"
 *
 * Three levels, set by the owner in Admin Console -> Access Control:
 *   NONE      (users.rfi_access false/NULL)                     -> 403 on every RFI route
 *   VIEW_ONLY (users.rfi_access true AND users.rfi_view_only true) -> may only READ RFIs.
 *             Every request that is not GET/HEAD (status, priority, reply, resubmit, reopen,
 *             create, sync, internal workflow, settings, share links ...) is refused with 403
 *             HERE, before the controller runs, before any upload is read and before any email
 *             is sent. RFI Settings and share-link routes are closed to them completely.
 *   ALL       (users.rfi_access true, view-only false/NULL)    -> full access (the per-RFI To/CC
 *             rule in RfiAccessInterceptor still decides which RFIs they may change).
 *
 * - OWNER: always ALL (no database lookup).
 * - Flags are read from the database on every call, so granting, switching or revoking takes
 *   effect immediately - no re-login needed.
 *
 * Which routes it guards is decided in WebConfig. Fails CLOSED: unknown user,
 * NULL flag or any doubt = 403.
 */
@Component
public class RfiModuleAccessInterceptor implements HandlerInterceptor {

    /** Message the app can show when a view-only person tries to change something. */
    public static final String VIEW_ONLY_MESSAGE =
            "You have view-only access to RFIs. You can read them but not change anything. Ask the owner for full access.";

    @Autowired
    private UserRepository userRepository;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("OPTIONS".equals(request.getMethod())) {
            return true; // CORS pre-flight carries no login
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Login required");
        }

        if (isOwner(auth)) {
            return true;
        }

        Level level = levelOf(auth.getName());
        if (level == Level.ALL) {
            return true;
        }
        if (level == Level.VIEW_ONLY) {
            String method = request.getMethod();
            boolean read = "GET".equals(method) || "HEAD".equals(method);
            String uri = request.getRequestURI() == null ? "" : request.getRequestURI();
            boolean managementRoute = uri.contains("/api/rfi-settings") || uri.contains("/api/rfi-share-links");
            if (read && !managementRoute) {
                return true;
            }
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, VIEW_ONLY_MESSAGE);
        }
        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "You do not have access to the RFI module. Ask the owner to grant it.");
    }

    /** True only for a non-owner the owner switched to VIEW ONLY. Owners are never view-only. */
    public boolean isViewOnly(Authentication auth) {
        return auth != null && auth.isAuthenticated() && !isOwner(auth)
                && levelOf(auth.getName()) == Level.VIEW_ONLY;
    }

    private enum Level { NONE, VIEW_ONLY, ALL }

    private boolean isOwner(Authentication auth) {
        return auth.getAuthorities().stream().anyMatch(a -> "ROLE_OWNER".equals(a.getAuthority()));
    }

    private Level levelOf(String username) {
        if (username == null) {
            return Level.NONE;
        }
        return userRepository.findModuleAccessByUsername(username)
                .map(row -> {
                    if (!Boolean.TRUE.equals(row.getRfi())) {
                        return Level.NONE;
                    }
                    return Boolean.TRUE.equals(row.getRfiViewOnly()) ? Level.VIEW_ONLY : Level.ALL;
                })
                .orElse(Level.NONE);
    }
}