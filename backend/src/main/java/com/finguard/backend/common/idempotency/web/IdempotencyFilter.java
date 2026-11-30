package com.finguard.backend.common.idempotency.web;

import com.finguard.backend.common.error.ApiError;
import com.finguard.backend.common.idempotency.service.IdempotencyResult;
import com.finguard.backend.common.idempotency.service.IdempotencyService;
import com.finguard.backend.common.tenant.TenantContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * HTTP filter intercepting mutating requests carrying {@code Idempotency-Key} (S1-04, 04 §3).
 * <ul>
 *   <li>Replays completed response with {@code Idempotent-Replayed: true} on identical payload.</li>
 *   <li>Rejects conflicting payload for same key with {@code 422 Unprocessable Entity}.</li>
 *   <li>Serializes concurrent requests so exactly one execution runs and others replay.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String IDEMPOTENT_REPLAYED_HEADER = "Idempotent-Replayed";
    private static final int MAX_KEY_LENGTH = 255;
    /** Creation requests are a few hundred bytes; anything bigger is refused before it is buffered. */
    private static final int MAX_JSON_BODY_BYTES = 1024 * 1024;
    /**
     * The only requests the header applies to (docs/API.md). Everything else is passed through untouched on purpose:
     * authentication and privacy requests carry passwords and tokens or return whole account exports, none of which may
     * be written to the replay cache.
     */
    private static final Pattern PROTECTED_PATHS = Pattern.compile(
            "^/api/(transactions|loans|investments|budgets|goals|goals/[^/]+/contributions|upload/csv)$");

    private final IdempotencyService idempotencyService;
    private final ObjectMapper objectMapper;

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !PROTECTED_PATHS.matcher(request.getRequestURI()).matches();
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain) throws ServletException, IOException {

        String key = request.getHeader(IDEMPOTENCY_KEY_HEADER);
        if (key == null || key.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }

        key = key.trim();
        if (key.length() > MAX_KEY_LENGTH) {
            sendError(response, HttpStatus.BAD_REQUEST, "Idempotency-Key header must not exceed 255 characters");
            return;
        }

        String userId = TenantContext.getCurrentTenantId();
        if (userId == null || userId.isBlank()) {
            // Unauthenticated request; allow security chain to handle 401
            filterChain.doFilter(request, response);
            return;
        }

        boolean isMultipart = request.getContentType() != null
                && request.getContentType().toLowerCase(Locale.ROOT).startsWith("multipart/");

        HttpServletRequest effectiveRequest;
        String requestHash;

        if (isMultipart) {
            try {
                StandardServletMultipartResolver resolver = new StandardServletMultipartResolver();
                MultipartHttpServletRequest multipartRequest = resolver.resolveMultipart(request);
                effectiveRequest = multipartRequest;
                requestHash = computeMultipartRequestHash(multipartRequest);
            } catch (Exception e) {
                log.debug("Failed to resolve multipart request for idempotency: {}", e.getMessage());
                filterChain.doFilter(request, response);
                return;
            }
        } else {
            try {
                CachedBodyHttpServletRequest cachedRequest =
                        new CachedBodyHttpServletRequest(request, MAX_JSON_BODY_BYTES);
                effectiveRequest = cachedRequest;
                requestHash = computeJsonRequestHash(cachedRequest);
            } catch (CachedBodyHttpServletRequest.BodyTooLargeException e) {
                sendError(response, HttpStatus.CONTENT_TOO_LARGE,
                        "The request body is too large for a request with an Idempotency-Key");
                return;
            }
        }

        IdempotencyResult result = idempotencyService.acquire(userId, key, requestHash);

        if (result.isMismatch()) {
            sendError(response, HttpStatus.UNPROCESSABLE_ENTITY,
                    "Idempotency key was previously used with a different request payload");
            return;
        }

        if (result.isConflict()) {
            sendError(response, HttpStatus.CONFLICT,
                    "A request with this idempotency key is currently being processed. Please retry shortly.");
            return;
        }

        if (result.isReplay()) {
            replayResponse(response, result);
            return;
        }

        // Brand new execution: wrap response to record status code and body
        ContentCachingResponseWrapper wrappedResponse = new ContentCachingResponseWrapper(response);
        boolean completedNormally = false;
        try {
            filterChain.doFilter(effectiveRequest, wrappedResponse);
            completedNormally = true;
        } catch (Exception e) {
            idempotencyService.recordFailure(userId, key);
            throw e;
        } finally {
            if (completedNormally) {
                int status = wrappedResponse.getStatus();
                byte[] bodyBytes = wrappedResponse.getContentAsByteArray();
                String body = new String(bodyBytes, StandardCharsets.UTF_8);

                // Only a success is replayed. Errors (validation, conflict, throttling, server faults) changed nothing,
                // so the claim is released and the client may retry with the same key once the cause is gone.
                if (status >= 200 && status < 300) {
                    idempotencyService.recordSuccess(userId, key, requestHash, status, body);
                } else {
                    idempotencyService.recordFailure(userId, key);
                }
                wrappedResponse.copyBodyToResponse();
            }
        }
    }

    private String computeJsonRequestHash(CachedBodyHttpServletRequest request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(request.getMethod().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            String uri = request.getRequestURI();
            if (request.getQueryString() != null) {
                uri += "?" + request.getQueryString();
            }
            digest.update(uri.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            byte[] body = request.getCachedBody();
            if (body != null && body.length > 0) {
                digest.update(body);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm missing", e);
        }
    }

    private String computeMultipartRequestHash(MultipartHttpServletRequest request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(request.getMethod().getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            String uri = request.getRequestURI();
            if (request.getQueryString() != null) {
                uri += "?" + request.getQueryString();
            }
            digest.update(uri.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            for (MultipartFile file : request.getFileMap().values()) {
                digest.update(file.getName().getBytes(StandardCharsets.UTF_8));
                digest.update((byte) ':');
                if (file.getOriginalFilename() != null) {
                    digest.update(file.getOriginalFilename().getBytes(StandardCharsets.UTF_8));
                }
                digest.update((byte) ':');
                digest.update(file.getBytes());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to hash multipart request", e);
        }
    }

    private void sendError(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        ApiError error = ApiError.of(status, message);
        objectMapper.writeValue(response.getOutputStream(), error);
    }

    private void replayResponse(HttpServletResponse response, IdempotencyResult result) throws IOException {
        response.setStatus(result.responseStatus() != null ? result.responseStatus() : 200);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(IDEMPOTENT_REPLAYED_HEADER, "true");
        if (result.responseBody() != null && !result.responseBody().isBlank()) {
            response.getOutputStream().write(result.responseBody().getBytes(StandardCharsets.UTF_8));
        }
    }
}

