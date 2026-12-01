package io.github.luc1ferxx.foodbank.security;


import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;


import java.io.IOException;
import java.util.Set;


/**
 * The CSRF check that stands in for a token (see AppConfig): refuses with 403 a request that can change something when
 * the browser marks it as sent by a page of another site or of another host of this site ({@code Sec-Fetch-Site}
 * {@code cross-site} or {@code same-site}). SameSite=Lax keeps the session cookie off a cross-site write but not off a
 * same-site one, and a login needs no cookie. A request marked {@code same-origin} or {@code none}, or without the
 * header (curl, k6, a browser that does not send it), passes. As a {@link OncePerRequestFilter} it checks the REQUEST
 * dispatch only, not the ERROR dispatch that answers an error the request already got.
 */
public class FetchMetadataFilter extends OncePerRequestFilter {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final ApiErrorResponseWriter apiErrorResponseWriter;


    public FetchMetadataFilter(ApiErrorResponseWriter apiErrorResponseWriter) {
        this.apiErrorResponseWriter = apiErrorResponseWriter;
    }


    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String site = request.getHeader("Sec-Fetch-Site");
        if (("same-site".equals(site) || "cross-site".equals(site)) && !SAFE_METHODS.contains(request.getMethod())) {
            apiErrorResponseWriter.write(request, response, HttpStatus.FORBIDDEN, "FORBIDDEN", "Access denied");
            return;
        }
        filterChain.doFilter(request, response);
    }
}
