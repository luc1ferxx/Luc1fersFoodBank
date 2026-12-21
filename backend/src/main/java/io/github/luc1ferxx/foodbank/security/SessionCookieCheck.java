package io.github.luc1ferxx.foodbank.security;


import org.springframework.boot.web.server.Cookie;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;


/**
 * Refuses to start with a prefixed session cookie name (server.servlet.session.cookie.name, SESSION_COOKIE_NAME) that
 * the other cookie settings break. Browsers drop a {@code __Host-} cookie unless it is Secure, has no Domain and the
 * Path /, and a {@code __Secure-} one unless it is Secure, matching the prefix in any case (RFC 6265bis, "Cookie Name
 * Prefixes"): every sign-in would answer 200 and leave the user signed out.
 */
@Component
public final class SessionCookieCheck {

    public SessionCookieCheck(ServerProperties serverProperties) {
        check(serverProperties.getServlet().getSession().getCookie(), serverProperties.getServlet().getContextPath());
    }


    static void check(Cookie cookie, String contextPath) {
        String name = cookie.getName();
        if (name == null) {
            return;
        }
        boolean secure = Boolean.TRUE.equals(cookie.getSecure());
        if (hasPrefix(name, "__Secure-") && !secure) {
            throw new IllegalArgumentException("The session cookie " + name
                    + " needs server.servlet.session.cookie.secure=true (SESSION_COOKIE_SECURE)");
        }
        if (hasPrefix(name, "__Host-")) {
            // Spring Session's default path is the context path, or / without one.
            String path = cookie.getPath() != null ? cookie.getPath()
                    : contextPath == null || contextPath.isEmpty() ? "/" : contextPath;
            if (!secure || StringUtils.hasLength(cookie.getDomain()) || !"/".equals(path)) {
                throw new IllegalArgumentException("The session cookie " + name
                        + " needs server.servlet.session.cookie.secure=true (SESSION_COOKIE_SECURE), no domain and the"
                        + " path /, got secure=" + cookie.getSecure() + ", domain=" + cookie.getDomain()
                        + ", path=" + path);
            }
        }
    }


    private static boolean hasPrefix(String name, String prefix) {
        return name.regionMatches(true, 0, prefix, 0, prefix.length());
    }
}
