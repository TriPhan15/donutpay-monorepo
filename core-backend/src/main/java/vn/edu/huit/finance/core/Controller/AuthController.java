package vn.edu.huit.finance.core.Controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.LockedException;
import org.springframework.web.bind.annotation.*;
import vn.edu.huit.finance.core.Dto.ApiResponse;
import vn.edu.huit.finance.core.Dto.AuthTokenResponseDto;
import vn.edu.huit.finance.core.Dto.ChangePasswordRequestDto;
import vn.edu.huit.finance.core.Dto.LogoutRequestDto;
import vn.edu.huit.finance.core.Dto.RefreshTokenRequestDto;
import vn.edu.huit.finance.core.Dto.RegisterRequestDto;
import vn.edu.huit.finance.core.Dto.ResetPasswordRequestDto;
import vn.edu.huit.finance.core.Entity.AuditAction;
import vn.edu.huit.finance.core.Entity.User;
import vn.edu.huit.finance.core.Exception.AccountAlreadyExistsException;
import vn.edu.huit.finance.core.Exception.InvalidTokenException;
import vn.edu.huit.finance.core.Exception.SocialLoginRejectedException;
import vn.edu.huit.finance.core.Exception.UserNotFoundException;
import vn.edu.huit.finance.core.Repository.UserRepository;
import vn.edu.huit.finance.core.Security.AuthPaths;
import vn.edu.huit.finance.core.Security.BearerToken;
import vn.edu.huit.finance.core.Security.ClientIp;
import vn.edu.huit.finance.core.Security.CustomUserDetailsService;
import vn.edu.huit.finance.core.Security.JwtUtil;
import vn.edu.huit.finance.core.Security.TokenRejection;
import vn.edu.huit.finance.core.Service.Audit.AuditActor;
import vn.edu.huit.finance.core.Service.Audit.SecurityAuditEvent;
import vn.edu.huit.finance.core.Service.AuthService;
import vn.edu.huit.finance.core.Service.LoginAttemptService;

import java.util.Locale;
import java.util.Set;

/**
 * Sign-up, sign-in and the credentials of the caller. Every sign-in attempt is recorded as a SecurityAuditEvent (a row of
 * its own, whatever becomes of the request): success, wrong credentials, lockout. Account and credential changes are
 * recorded by AuthService inside their transactions.
 */
@RestController
@RequestMapping(AuthPaths.BASE)
public class AuthController {
    // The same text for a registered and an unregistered email, and without the email: the answer reveals neither.
    private static final String FORGOT_PASSWORD_MESSAGE = "Nếu email đã đăng ký, mã OTP sẽ được gửi tới email đó.";
    private static final String CHANGE_PASSWORD_SUCCESS_MESSAGE = "Đổi mật khẩu thành công!";
    private static final String LOGOUT_SUCCESS_MESSAGE = "Đăng xuất thành công!";
    private static final String REFRESH_SUCCESS_MESSAGE = "Refresh token thành công";
    private static final String MSG_TOKEN_MISSING = "Thiếu token xác thực";
    private static final String MSG_LOGIN_SUCCESS = "Đăng nhập thành công";
    private static final String MSG_ACCOUNT_NOT_FOUND = "Không tìm thấy tài khoản với email này!";
    private static final String MSG_ACCOUNT_LOCKED = "Tài khoản đã bị khóa. Vui lòng liên hệ quản trị viên.";

    private static final String AUDIT_LOGIN_SUCCESS = "Đăng nhập App Mobile bằng mật khẩu";
    private static final String AUDIT_LOGIN_FAILED = "Sai thông tin đăng nhập hoặc tài khoản không dùng được";
    private static final String AUDIT_LOCKED_ATTEMPT = "Tài khoản hoặc IP đang bị khóa vẫn gửi lệnh đăng nhập";
    private static final String AUDIT_LOGIN_ACCOUNT_LOCKED = "Đăng nhập đúng mật khẩu nhưng tài khoản đã bị quản trị viên khóa";
    private static final String AUDIT_LOCK_TRIGGERED = "Khóa đăng nhập 15 phút sau quá nhiều lần nhập sai (brute-force)";
    private static final String AUDIT_SOCIAL_LOGIN_SUCCESS = "Đăng nhập App Mobile qua %s";
    private static final String AUDIT_SOCIAL_LOGIN_FAILED = "Đăng nhập qua %s thất bại";
    private static final String AUDIT_SOCIAL_LOGIN_LOCKED = "Đăng nhập qua %s bị từ chối: tài khoản đã bị khóa";
    // A provider name the client sent is only repeated in the audit row when it is one the server supports.
    private static final Set<String> SOCIAL_PROVIDERS = Set.of("google", "facebook");
    private static final String UNSUPPORTED_PROVIDER = "nhà cung cấp không hỗ trợ";

    @Autowired  private org.springframework.security.authentication.AuthenticationManager authenticationManager;
    @Autowired  private UserRepository userRepository;
    @Autowired  private JwtUtil jwtUtil;
    @Autowired  private LoginAttemptService loginAttemptService;
    @Autowired  private AuthService authService;
    @Autowired  private vn.edu.huit.finance.core.Service.SocialAuthService socialAuthService;
    @Autowired  private ApplicationEventPublisher eventPublisher;

    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterRequestDto request) {
        // AuthService refuses a taken email or username, builds the account from the DTO (role, wallet and every other
        // field are the server's) and stores it with its audit row in one transaction.
        try {
            authService.register(request);
        } catch (AccountAlreadyExistsException e) {
            return ResponseEntity.status(400).body(java.util.Map.of("code", 400, "message", e.getMessage()));
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            return ResponseEntity.status(400).body(java.util.Map.of(
                    "code", 400, "message", "Email hoặc số điện thoại đã tồn tại."));
        }

        java.util.Map<String, Object> response = new java.util.HashMap<>();
        response.put("code", 200);
        response.put("message", "Đăng ký thành công!");
        return ResponseEntity.ok(response);
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@RequestBody java.util.Map<String, String> loginRequest, HttpServletRequest request) {
        String email = loginRequest.get("email");
        String password = loginRequest.get("password");
        String ipAddress = ClientIp.of(request);

        try {
            loginAttemptService.assertLoginAllowed(email, ipAddress);

            // Read BEFORE the password check: if the password is changed or reset while the check runs, the tokens carry
            // the version the checked password belonged to and are refused, instead of outliving the change.
            java.util.Optional<Integer> checkedVersion = userRepository.findByEmail(email).map(User::getCredentialsVersion);

            authenticationManager.authenticate(
                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(email, password)
            );
            loginAttemptService.recordSuccess(email, ipAddress);

            User user = userRepository.findByEmail(email)
                    .orElseThrow(() -> new UserNotFoundException(MSG_ACCOUNT_NOT_FOUND));
            Integer credentialsVersion = checkedVersion.orElseThrow(() -> new UserNotFoundException(MSG_ACCOUNT_NOT_FOUND));

            String token = jwtUtil.generateToken(email, credentialsVersion);
            String refreshToken = jwtUtil.generateRefreshToken(email, credentialsVersion);

            authService.markLoggedIn(user);
            eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_LOGIN_SUCCESS, AuditActor.of(user),
                    user.getId(), AUDIT_LOGIN_SUCCESS));

            return signedIn(token, refreshToken, user, user.getUsername());

        } catch (LockedException e) {
            publishLoginRefusal(AuditAction.AUTH_LOGIN_LOCKED, email, AUDIT_LOCKED_ATTEMPT);
            return ResponseEntity.status(429).body(java.util.Map.of("message", "Tài khoản hoặc IP của bạn đang bị tạm khóa 15 phút do nhập sai quá 5 lần!"));
        } catch (org.springframework.security.core.AuthenticationException e) {
            // Admin-locked account, right password: say so, and do not count it toward the 5-try lockout.
            if (authService.isLockedAccountWithRightPassword(email, password)) {
                publishLoginRefusal(AuditAction.AUTH_LOGIN_FAILED, email, AUDIT_LOGIN_ACCOUNT_LOCKED);
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(java.util.Map.of(
                        "code", TokenRejection.ACCOUNT_LOCKED.name(), "message", MSG_ACCOUNT_LOCKED));
            }
            loginAttemptService.recordFailure(email, ipAddress);
            try {
                loginAttemptService.assertLoginAllowed(email, ipAddress);
            } catch (LockedException lockedException) {
                publishLoginRefusal(AuditAction.AUTH_LOGIN_LOCKED, email, AUDIT_LOCK_TRIGGERED);
                return ResponseEntity.status(429).body(java.util.Map.of("message", "Tài khoản hoặc IP của bạn đang bị tạm khóa 15 phút do nhập sai quá 5 lần!"));
            }
            publishLoginRefusal(AuditAction.AUTH_LOGIN_FAILED, email, AUDIT_LOGIN_FAILED);
            return ResponseEntity.status(401).body(java.util.Map.of("message", "Sai email hoặc mật khẩu!"));
        }
    }

    /** The answer of a successful sign-in, the same for both ways: the token pair and who signed in. */
    private static ResponseEntity<?> signedIn(String token, String refreshToken, User user, String email) {
        java.util.Map<String, Object> userData = new java.util.HashMap<>();
        userData.put("id", user.getId());
        userData.put("email", email);
        userData.put("role", user.getRole());

        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("token", token);
        data.put("refreshToken", refreshToken);
        data.put("user", userData);

        java.util.Map<String, Object> response = new java.util.HashMap<>();
        response.put("code", 200);
        response.put("message", MSG_LOGIN_SUCCESS);
        response.put("data", data);
        return ResponseEntity.ok(response);
    }

    /** A refused sign-in: the email typed in is only the claimed identity, no account is looked up for it. */
    private void publishLoginRefusal(AuditAction action, String claimedEmail, String description) {
        eventPublisher.publishEvent(SecurityAuditEvent.of(action, AuditActor.unauthenticated(claimedEmail), null, description));
    }

    /** The provider as the audit row names it: lower case, and only when the server supports it. */
    private static String providerName(String provider) {
        String name = provider == null ? "" : provider.trim().toLowerCase(Locale.ROOT);
        return SOCIAL_PROVIDERS.contains(name) ? name : UNSUPPORTED_PROVIDER;
    }


    @PostMapping("/social-login")
    public ResponseEntity<?> socialLogin(@RequestBody java.util.Map<String, String> req) {
        String provider = req.get("provider");
        String token = req.get("token");
        if (provider == null || token == null) {
            return ResponseEntity.status(400)
                    .body(java.util.Map.of("message", "Thiếu provider hoặc token"));
        }

        // Only a refusal of the provider's token is a 401. Any other failure (database, bug) is not the caller's fault:
        // it goes to GlobalExceptionHandler (500) instead of being passed off as a bad token.
        final User user;
        try {
            user = socialAuthService.authenticate(provider, token);
        } catch (SocialLoginRejectedException e) {
            // The provider's token is opaque: nobody is named, only the provider (when it is one the server supports).
            publishLoginRefusal(AuditAction.AUTH_LOGIN_FAILED, null,
                    String.format(AUDIT_SOCIAL_LOGIN_FAILED, providerName(provider)));
            return ResponseEntity.status(401).body(java.util.Map.of("message", SocialLoginRejectedException.MESSAGE));
        }

        if (CustomUserDetailsService.isLocked(user)) {
            // The provider vouched for the email, so the account is named in the audit row; no token, no sign-in time.
            eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_LOGIN_FAILED, AuditActor.of(user),
                    user.getId(), String.format(AUDIT_SOCIAL_LOGIN_LOCKED, providerName(provider))));
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(java.util.Map.of("message", TokenRejection.ACCOUNT_LOCKED.getMessage()));
        }

        authService.markLoggedIn(user);
        eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_LOGIN_SUCCESS, AuditActor.of(user),
                user.getId(), String.format(AUDIT_SOCIAL_LOGIN_SUCCESS, providerName(provider))));
        String jwt = jwtUtil.generateToken(user.getEmail(), user.getCredentialsVersion());
        String refreshToken = jwtUtil.generateRefreshToken(user.getEmail(), user.getCredentialsVersion());

        return signedIn(jwt, refreshToken, user, user.getEmail());
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<ApiResponse<String>> forgotPassword(@RequestParam String email) {
        authService.generateAndSendOtp(email);

        ApiResponse<String> response = ApiResponse.<String>builder()
                .code(200)
                .message(FORGOT_PASSWORD_MESSAGE)
                .build();
        return ResponseEntity.ok(response);
    }

    // JSON body, not query parameters: the OTP and the new password must not end up in access logs.
    @PostMapping("/reset-password")
    public ResponseEntity<ApiResponse<String>> resetPassword(@Valid @RequestBody ResetPasswordRequestDto request) {
        authService.verifyOtpAndResetPassword(request.getEmail(), request.getOtp(), request.getNewPassword());

        ApiResponse<String> response = ApiResponse.<String>builder()
                .code(200)
                .message("Đổi mật khẩu thành công! Vui lòng đăng nhập lại.")
                .build();
        return ResponseEntity.ok(response);
    }

    // Every session opened with the old password ends, on every device; this one continues with the token pair returned.
    @PutMapping(AuthPaths.CHANGE_PASSWORD)
    public ResponseEntity<ApiResponse<AuthTokenResponseDto>> changePassword(
            @Valid @RequestBody ChangePasswordRequestDto request,
            @RequestHeader(HttpHeaders.AUTHORIZATION) String authorization) {
        AuthTokenResponseDto tokens = authService.changePassword(request, bearerTokenOf(authorization));
        return ApiResponses.respond(HttpStatus.OK, CHANGE_PASSWORD_SUCCESS_MESSAGE, tokens);
    }

    // The body is optional: a client that sends its refresh token gets that one revoked too.
    @PostMapping(AuthPaths.LOGOUT)
    public ResponseEntity<ApiResponse<Void>> logout(
            @RequestHeader(HttpHeaders.AUTHORIZATION) String authorization,
            @Valid @RequestBody(required = false) LogoutRequestDto request) {
        authService.logout(bearerTokenOf(authorization), request == null ? null : request.getRefreshToken());

        return ResponseEntity.ok(ApiResponse.<Void>builder()
                .code(HttpStatus.OK.value())
                .message(LOGOUT_SUCCESS_MESSAGE)
                .build());
    }

    // Dùng cho forward_auth của Caddy trước /ai/donut/* và /ai/spade/*. Toàn bộ việc kiểm tra token (chữ ký, loại ACCESS,
    // hết hạn, danh sách thu hồi, phiên bản mật khẩu, tài khoản bị khóa) đã do JwtAuthFilter làm; token không dùng được
    // thì JsonAuthenticationEntryPoint trả 401/403 trước khi tới đây. Tới được đây nghĩa là hợp lệ: 204, không có body.
    @GetMapping(AuthPaths.CHECK)
    public ResponseEntity<Void> checkAccessToken() {
        return ResponseEntity.noContent().build();
    }

    private String bearerTokenOf(String authorizationHeader) {
        return BearerToken.extract(authorizationHeader).orElseThrow(() -> new InvalidTokenException(MSG_TOKEN_MISSING));
    }
    // Same answer as before ({code, message, data: {token, refreshToken}}); the refresh token sent is used up. A refused
    // token is an InvalidTokenException, i.e. 401.
    @PostMapping("/refresh")
    public ResponseEntity<ApiResponse<AuthTokenResponseDto>> refreshToken(@Valid @RequestBody RefreshTokenRequestDto request) {
        AuthTokenResponseDto tokens = authService.refresh(request.getRefreshToken());
        return ApiResponses.respond(HttpStatus.OK, REFRESH_SUCCESS_MESSAGE, tokens);
    }
}