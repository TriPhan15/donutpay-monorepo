package vn.edu.huit.finance.core.Security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.security.web.access.AccessDeniedHandlerImpl;
import vn.edu.huit.finance.core.Dto.ApiResponse;
import vn.edu.huit.finance.core.Service.Audit.SecurityAuditEvent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Answers a signed-in caller that a URL rule of SecurityConfig refuses (a user on /api/admin/**, on /admin/**), after
 * recording it as AUTH_ACCESS_DENIED. Spring Security only calls it for an authenticated caller: one without a session or
 * token goes to the authentication entry point (401, or the login page) instead and is not recorded here. The API chain
 * answers with the ApiResponse JSON every other 403 of the API uses; the admin pages forward to a 403 page of their own.
 */
public class AuditingAccessDeniedHandler implements AccessDeniedHandler {

    /** The message of every 403 of the API, also the one GlobalExceptionHandler answers for @PreAuthorize. */
    public static final String MSG_ACCESS_DENIED = "Bảo mật: Bạn không có quyền (Role) để thực hiện hành động này!";
    /** The friendly 403 page of the admin pages (status stays 403), instead of the container's Whitelabel page. */
    public static final String ADMIN_ACCESS_DENIED_PAGE = "/admin/access-denied";
    private static final String REASON_URL_RULE = "Quy tắc phân quyền theo URL";

    private final ApplicationEventPublisher eventPublisher;
    private final AccessDeniedHandler answer;

    private AuditingAccessDeniedHandler(ApplicationEventPublisher eventPublisher, AccessDeniedHandler answer) {
        this.eventPublisher = eventPublisher;
        this.answer = answer;
    }

    /** For the API: a JSON ApiResponse with code 403. */
    public static AuditingAccessDeniedHandler json(ApplicationEventPublisher eventPublisher, ObjectMapper objectMapper) {
        return new AuditingAccessDeniedHandler(eventPublisher, (request, response, exception) -> {
            response.setStatus(HttpStatus.FORBIDDEN.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            objectMapper.writeValue(response.getWriter(), ApiResponse.<Void>builder()
                    .code(HttpStatus.FORBIDDEN.value())
                    .message(MSG_ACCESS_DENIED)
                    .build());
        });
    }

    /** For the admin pages: a 403 forwarded to {@link #ADMIN_ACCESS_DENIED_PAGE}. */
    public static AuditingAccessDeniedHandler page(ApplicationEventPublisher eventPublisher) {
        AccessDeniedHandlerImpl forwardToPage = new AccessDeniedHandlerImpl();
        forwardToPage.setErrorPage(ADMIN_ACCESS_DENIED_PAGE);
        return new AuditingAccessDeniedHandler(eventPublisher, forwardToPage);
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException exception)
            throws IOException, ServletException {
        eventPublisher.publishEvent(
                SecurityAuditEvent.accessDenied(REASON_URL_RULE, request.getMethod(), request.getRequestURI()));
        answer.handle(request, response, exception);
    }
}
