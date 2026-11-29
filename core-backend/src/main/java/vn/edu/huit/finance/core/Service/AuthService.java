package vn.edu.huit.finance.core.Service;

import io.jsonwebtoken.JwtException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vn.edu.huit.finance.core.Dto.AuthTokenResponseDto;
import vn.edu.huit.finance.core.Dto.ChangePasswordRequestDto;
import vn.edu.huit.finance.core.Dto.RegisterRequestDto;
import vn.edu.huit.finance.core.Entity.AuditAction;
import vn.edu.huit.finance.core.Entity.User;
import vn.edu.huit.finance.core.Exception.AccountAlreadyExistsException;
import vn.edu.huit.finance.core.Exception.CredentialsChangeConflictException;
import vn.edu.huit.finance.core.Exception.InvalidOtpException;
import vn.edu.huit.finance.core.Exception.InvalidPasswordException;
import vn.edu.huit.finance.core.Exception.InvalidTokenException;
import vn.edu.huit.finance.core.Exception.OtpRequestLimitedException;
import vn.edu.huit.finance.core.Exception.UserNotFoundException;
import vn.edu.huit.finance.core.Repository.UserRepository;
import vn.edu.huit.finance.core.Security.CurrentUserProvider;
import vn.edu.huit.finance.core.Security.CustomUserDetailsService;
import vn.edu.huit.finance.core.Security.JwtUtil;
import vn.edu.huit.finance.core.Security.Roles;
import vn.edu.huit.finance.core.Security.TokenClaims;
import vn.edu.huit.finance.core.Security.TokenType;
import vn.edu.huit.finance.core.Service.Audit.AuditActor;
import vn.edu.huit.finance.core.Service.Audit.AuditEntry;
import vn.edu.huit.finance.core.Service.Audit.SecurityAuditEvent;
import vn.edu.huit.finance.core.Service.Cache.StatisticsChange;
import vn.edu.huit.finance.core.Service.Cache.StatisticsChangedEvent;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Accounts and their credentials: registration, password change and reset, logout and token refresh. Every change of an
 * account or of its sessions is recorded in action_logs inside its own transaction (AuditLogService.record): the password
 * is written by a bulk UPDATE, which Envers never sees, so these rows are its audit trail. Every refusal (a wrong old
 * password, a wrong OTP, a refused refresh token) is recorded too, as a SecurityAuditEvent written on its own, so that it
 * stays although the transaction of the refused request rolls back. Descriptions are fixed texts: never a password, a
 * hash, an OTP or a token.
 */
@Slf4j
@Service
public class AuthService {

    private static final String AUDIT_DESC_REGISTERED = "Người dùng tự đăng ký tài khoản qua App Mobile";
    private static final String AUDIT_DESC_SOCIAL_REGISTERED = "Tài khoản được tạo khi đăng nhập lần đầu qua %s";
    private static final String AUDIT_DESC_CHANGE_PASSWORD = "Người dùng đổi mật khẩu; mọi phiên đăng nhập cũ đã kết thúc";
    private static final String AUDIT_DESC_CHANGE_PASSWORD_REJECTED = "Đổi mật khẩu bị từ chối: mật khẩu cũ không đúng";
    private static final String AUDIT_DESC_RESET_REQUESTED = "Đã gửi mã OTP đặt lại mật khẩu qua email";
    private static final String AUDIT_DESC_RESET_UNKNOWN_EMAIL = "Yêu cầu mã OTP cho một email không có tài khoản";
    private static final String AUDIT_DESC_RESET_REJECTED = "Đặt lại mật khẩu bị từ chối: %s";
    private static final String AUDIT_DESC_RESET_PASSWORD = "Người dùng đặt lại mật khẩu bằng mã OTP; mọi phiên đăng nhập cũ đã kết thúc";
    private static final String AUDIT_DESC_LOGOUT = "Người dùng đăng xuất; token của phiên đã bị thu hồi";
    private static final String AUDIT_DESC_REFRESH_REJECTED = "Làm mới phiên đăng nhập bị từ chối: %s";
    private static final String MSG_OLD_PASSWORD_INCORRECT = "Mật khẩu cũ không chính xác";
    private static final String MSG_NEW_PASSWORD_SAME_AS_OLD = "Mật khẩu mới phải khác mật khẩu cũ";
    // One answer for every refused refresh, so a caller cannot tell which check its token failed.
    private static final String MSG_REFRESH_TOKEN_INVALID = "Refresh token không hợp lệ hoặc đã hết hạn";
    private static final String MSG_USER_NOT_FOUND = "Không tìm thấy người dùng";
    private static final String MSG_EMAIL_TAKEN = "Email đã được đăng ký. Vui lòng dùng email khác.";
    private static final String MSG_USERNAME_TAKEN = "Tên đăng nhập đã tồn tại.";
    private static final String MSG_CREDENTIALS_CHANGED_MEANWHILE =
            "Mật khẩu vừa được thay đổi bởi một yêu cầu khác. Vui lòng thử lại.";
    // The one row of the user: anything else means the guarded UPDATE did not apply.
    private static final int ROWS_OF_ONE_USER = 1;
    // The prefix of the unique placeholder phone of an account created by a social sign-in ("GO_...", "FA_...").
    private static final int SOCIAL_PHONE_PREFIX_LENGTH = 2;
    private static final String SOCIAL_PHONE_FORMAT = "%s_%s";

    /** Why a refresh token was refused: the text for the server log, and the one for the audit row. */
    private enum RefreshRefusal {
        NO_TOKEN("no token", "không có refresh token"),
        UNUSABLE_TOKEN("unusable token", "token không dùng được (sai chữ ký, hết hạn hoặc không phải refresh token)"),
        UNKNOWN_SUBJECT("unknown subject", "tài khoản của token không còn tồn tại"),
        ACCOUNT_LOCKED("account locked", "tài khoản đã bị khóa"),
        REVOKED("token already used or revoked", "token đã được dùng hoặc đã bị thu hồi"),
        OUTDATED("token issued before the last password change", "token được cấp trước lần đổi mật khẩu gần nhất");

        private final String logReason;
        private final String auditReason;

        RefreshRefusal(String logReason, String auditReason) {
            this.logReason = logReason;
            this.auditReason = auditReason;
        }
    }

    private static final int OTP_LENGTH = 6;
    private static final String OTP_FORMAT = "%0" + OTP_LENGTH + "d";
    // Exclusive upper bound of the drawn number: every OTP from 000000 to 999999 is possible.
    private static final int OTP_BOUND = (int) Math.pow(10, OTP_LENGTH);
    private static final Duration OTP_VALIDITY = Duration.ofMinutes(5);
    private static final int OTP_MAX_FAILED_ATTEMPTS = 3;
    // Matches the 60 s resend cooldown of the mobile app.
    private static final Duration OTP_REQUEST_COOLDOWN = Duration.ofSeconds(60);
    private static final int OTP_MAX_REQUESTS_PER_WINDOW = 5;
    private static final Duration OTP_REQUEST_WINDOW = Duration.ofHours(1);
    private static final String MSG_OTP_REQUEST_LIMITED = "Bạn yêu cầu mã quá nhiều lần. Vui lòng thử lại sau.";
    private static final String OTP_MAIL_SUBJECT = "Mã xác thực Quên mật khẩu (Finance App)";
    private static final String OTP_MAIL_TEXT =
            "Mã OTP của bạn là: %s. Mã có hiệu lực trong %d phút. Vui lòng không chia sẻ mã này cho bất kỳ ai.";
    private static final String MSG_OTP_EXPIRED = "Mã OTP không tồn tại hoặc đã hết hạn. Vui lòng yêu cầu gửi lại mã mới.";
    private static final String MSG_OTP_WRONG = "Mã OTP không chính xác. Bạn còn %d lần thử.";
    private static final String MSG_OTP_ATTEMPTS_EXHAUSTED =
            "Bạn đã nhập sai OTP quá số lần cho phép. Vui lòng yêu cầu gửi lại mã mới.";

    @Autowired
    private AsyncMailSender mailSender;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private CurrentUserProvider currentUserProvider;

    @Autowired
    private AuditLogService auditLogService;

    @Autowired
    private TokenBlacklistService tokenBlacklistService;

    @Autowired
    private JwtUtil jwtUtil;

    @Autowired
    private CustomUserDetailsService userDetailsService;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @PersistenceContext
    private EntityManager entityManager;

    // Shared by every instance of the API (Redis), so an OTP mailed by one instance can be checked by another.
    @Autowired
    private PasswordResetOtpStore otpStore;

    // Not injected: these defaults are what production uses; tests replace them to control time and the draw.
    private Clock clock = Clock.systemUTC();
    private SecureRandom secureRandom = new SecureRandom();

    /**
     * Stores an account the caller registered for themselves, with its USER_CREATED audit row, in one transaction: the
     * client chose its username, email, phone and password and nothing else (role USER, an empty wallet). An email or a
     * username another account has is refused with AccountAlreadyExistsException; the unique keys refuse a race between
     * two registrations that both passed this check (DataIntegrityViolationException).
     */
    @Transactional
    public User register(RegisterRequestDto request) {
        assertEmailAndUsernameFree(request);
        User user = new User();
        user.setUsername(request.getUsername());
        user.setEmail(request.getEmail());
        user.setPhone(request.getPhone());
        user.setRole(Roles.USER);
        user.setPassword(passwordEncoder.encode(request.getPassword()));

        User registered = userRepository.save(user);
        eventPublisher.publishEvent(StatisticsChangedEvent.of(StatisticsChange.ACCOUNT_CREATED));
        auditLogService.record(AuditEntry.of(AuditAction.USER_CREATED, AuditActor.of(registered), registered.getId(),
                AUDIT_DESC_REGISTERED));
        log.info("Account registered, userId={}", registered.getId());
        return registered;
    }

    private void assertEmailAndUsernameFree(RegisterRequestDto request) {
        if (request.getEmail() != null && userRepository.findByEmail(request.getEmail()).isPresent()) {
            throw new AccountAlreadyExistsException(MSG_EMAIL_TAKEN);
        }
        if (request.getUsername() != null && userRepository.findByUsername(request.getUsername()).isPresent()) {
            throw new AccountAlreadyExistsException(MSG_USERNAME_TAKEN);
        }
    }

    /**
     * True only for an account an admin has locked whose password is the one typed in. The sign-in refuses a locked account
     * before it checks the password; this check lets it say "locked" to the owner only, never to someone guessing.
     */
    public boolean isLockedAccountWithRightPassword(String email, String rawPassword) {
        if (email == null || rawPassword == null) {
            return false;
        }
        return userRepository.findByEmail(email)
                .filter(CustomUserDetailsService::isLocked)
                .map(User::getPassword)
                .map(hash -> passwordEncoder.matches(rawPassword, hash))
                .orElse(false);
    }

    /**
     * Records that the user has just signed in, whatever the way (password, social provider): the time of the sign-in and
     * of the latest action, in one UPDATE of those two columns. The user was read before the password check, so saving it
     * would write back the wallet, the lock and the customer label it had then, over what another request committed
     * meanwhile.
     */
    public void markLoggedIn(User user) {
        if (userRepository.updateLoginTimes(user.getId(), LocalDateTime.now()) != ROWS_OF_ONE_USER) {
            log.warn("Sign-in not recorded: the account is gone, userId={}", user.getId());
        }
    }

    /**
     * Stores the account of a first sign-in through a social provider whose identity has been verified, with its
     * USER_CREATED audit row, in one transaction. The password is random and never told to anybody (the account signs in
     * through the provider); the phone is a unique placeholder.
     */
    @Transactional
    public User registerSocialAccount(String email, String provider) {
        String providerName = provider.toLowerCase(Locale.ROOT);
        User user = new User();
        user.setEmail(email);
        user.setUsername(email);
        user.setPassword(passwordEncoder.encode(UUID.randomUUID().toString()));
        user.setPhone(String.format(SOCIAL_PHONE_FORMAT,
                providerName.substring(0, SOCIAL_PHONE_PREFIX_LENGTH).toUpperCase(Locale.ROOT), UUID.randomUUID()));
        user.setRole(Roles.USER);

        User registered = userRepository.save(user);
        eventPublisher.publishEvent(StatisticsChangedEvent.of(StatisticsChange.ACCOUNT_CREATED));
        auditLogService.record(AuditEntry.of(AuditAction.USER_CREATED, AuditActor.of(registered), registered.getId(),
                String.format(AUDIT_DESC_SOCIAL_REGISTERED, providerName)));
        log.info("Account created by a social sign-in, userId={}, provider={}", registered.getId(), providerName);
        return registered;
    }

    /**
     * Mails a new OTP when the email has an account, and answers the same way when it has none (the controller's text
     * does not say which): the request limit runs first, for known and unknown emails alike, so neither the answer
     * text nor the request limit depends on whether the email is registered. The mail is handed to AsyncMailSender and
     * sent outside the request, so the response time does not tell either, and an SMTP failure is only logged instead
     * of turning into a 500. Re-requesting cannot be used to guess the code: the limit is what bounds how many fresh
     * codes (each with its own 3 guesses) an email can get.
     */
    public void generateAndSendOtp(String email) {
        if (!otpStore.tryRegisterIssue(email, clock.instant(), OTP_REQUEST_COOLDOWN, OTP_MAX_REQUESTS_PER_WINDOW,
                OTP_REQUEST_WINDOW)) {
            log.warn("Password-reset code request refused: too many requests for one email");
            throw new OtpRequestLimitedException(MSG_OTP_REQUEST_LIMITED);
        }
        Optional<User> account = userRepository.findByEmail(email);
        if (account.isEmpty()) {
            publishResetRefusal(email, null, AUDIT_DESC_RESET_UNKNOWN_EMAIL);
            return;
        }

        String otp = String.format(OTP_FORMAT, secureRandom.nextInt(OTP_BOUND));
        // A new OTP replaces the pending one, so the old code stops working and the attempt counter starts over.
        otpStore.save(email, otp, clock.instant(), OTP_VALIDITY);

        SimpleMailMessage message = new SimpleMailMessage();
        message.setTo(email);
        message.setSubject(OTP_MAIL_SUBJECT);
        message.setText(String.format(OTP_MAIL_TEXT, otp, OTP_VALIDITY.toMinutes()));
        mailSender.send(message);

        // The requester is not signed in: whoever asked only claims the email, the account is the target.
        eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_PASSWORD_RESET_REQUESTED,
                AuditActor.unauthenticated(email), account.get().getId(), AUDIT_DESC_RESET_REQUESTED));
    }

    /**
     * Sets the new password and ends every session of the account, on every device (credentials version + 1): whoever
     * knew the old password is locked out. No tokens are handed out, the client signs in again with the new password.
     * The AUTH_PASSWORD_RESET audit row is written in the same transaction, once the password is: all three commit
     * together or not at all. A refused OTP is recorded as AUTH_PASSWORD_RESET_REJECTED, on its own.
     */
    @Transactional
    public void verifyOtpAndResetPassword(String email, String otp, String newPassword) {
        // Consumed before the database work: if that fails the user requests a new OTP, but the code is never replayable.
        consumeOtp(email, otp);

        User user = lockUser(userRepository.findByEmail(email).orElseThrow());
        replacePasswordAndEndAllSessions(user, newPassword);
        auditLogService.record(AuditEntry.of(AuditAction.AUTH_PASSWORD_RESET, AuditActor.of(user), user.getId(),
                AUDIT_DESC_RESET_PASSWORD));

        log.info("Password reset via OTP, userId={}, credentialsVersion={}", user.getId(), user.getCredentialsVersion());
    }

    /**
     * Checks the submitted code against the pending OTP of {@code email} in one atomic step per email. The OTP is
     * consumed on success and dropped once it has expired or used up its failed attempts; in both cases a new one has
     * to be requested.
     */
    private void consumeOtp(String email, String submittedCode) {
        PasswordResetOtpStore.OtpCheck check =
                otpStore.check(email, submittedCode, clock.instant(), OTP_MAX_FAILED_ATTEMPTS);
        // Message to reject with; null means the code was accepted.
        String rejection = switch (check.outcome()) {
            case ACCEPTED -> null;
            case NOT_PENDING -> MSG_OTP_EXPIRED;
            case ATTEMPTS_EXHAUSTED -> MSG_OTP_ATTEMPTS_EXHAUSTED;
            case WRONG -> String.format(MSG_OTP_WRONG, OTP_MAX_FAILED_ATTEMPTS - check.failedAttempts());
        };

        if (rejection != null) {
            log.warn("Password reset rejected: {}", rejection);
            publishResetRefusal(email, null, String.format(AUDIT_DESC_RESET_REJECTED, rejection));
            throw new InvalidOtpException(rejection);
        }
    }

    /** Whoever asked is not signed in and only claims the email; the account is the target when it is known. */
    private void publishResetRefusal(String email, Long accountId, String description) {
        eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_PASSWORD_RESET_REJECTED,
                AuditActor.unauthenticated(email), accountId, description));
    }

    /**
     * Changes the password of the authenticated caller; the user comes from the SecurityContext, never from the request.
     * The row is locked and read again first, so two changes at the same time queue up and the second one is checked
     * against the password the first one set. The credentials version goes up in the same transaction, which ends every
     * session opened with the old password on every device (the access token of this request also goes on the
     * blacklist), and the caller gets a new token pair so that this device stays signed in. The AUTH_PASSWORD_CHANGED
     * audit row joins the same transaction: if it cannot be written, the new password is rolled back with it. A wrong old
     * password is recorded (AUTH_PASSWORD_CHANGE_REJECTED, on its own): somebody holding a session may be guessing.
     */
    @Transactional
    public AuthTokenResponseDto changePassword(ChangePasswordRequestDto request, String accessToken) {
        User user = lockUser(currentUserProvider.getCurrentUser());

        if (!passwordEncoder.matches(request.getOldPassword(), user.getPassword())) {
            log.warn("Change password rejected: wrong old password, userId={}", user.getId());
            eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_PASSWORD_CHANGE_REJECTED,
                    AuditActor.of(user), user.getId(), AUDIT_DESC_CHANGE_PASSWORD_REJECTED));
            throw new InvalidPasswordException(MSG_OLD_PASSWORD_INCORRECT);
        }
        if (request.getOldPassword().equals(request.getNewPassword())) {
            log.warn("Change password rejected: new password equals old password, userId={}", user.getId());
            throw new InvalidPasswordException(MSG_NEW_PASSWORD_SAME_AS_OLD);
        }

        replacePasswordAndEndAllSessions(user, request.getNewPassword());
        tokenBlacklistService.revoke(accessToken);

        auditLogService.record(AuditEntry.of(AuditAction.AUTH_PASSWORD_CHANGED, AuditActor.of(user), user.getId(),
                AUDIT_DESC_CHANGE_PASSWORD));
        log.info("Password changed, userId={}, credentialsVersion={}", user.getId(), user.getCredentialsVersion());
        return issueTokens(user);
    }

    /**
     * Ends the session of the authenticated caller: the access token that authorised the call is revoked and, when the
     * client sends it, so is the refresh token (otherwise the app could simply sign in again with it). All or nothing.
     */
    @Transactional
    public void logout(String accessToken, String refreshToken) {
        User user = currentUserProvider.getCurrentUser();

        tokenBlacklistService.revoke(accessToken);
        if (refreshToken != null && !refreshToken.isBlank()) {
            tokenBlacklistService.revokeIfValid(refreshToken);
        }

        auditLogService.record(AuditEntry.of(AuditAction.AUTH_LOGOUT, AuditActor.of(user), user.getId(), AUDIT_DESC_LOGOUT));
        log.info("User logged out, userId={}", user.getId());
    }

    /**
     * Trades a refresh token for a new pair and revokes it in the same transaction (rotation), so a refresh token works
     * once. Only a signed, unexpired token of type REFRESH that carries a credentials version gets past the first check;
     * an access token is refused here like any other unusable token. The user's row is locked BEFORE the blacklist is
     * read: two refreshes with the same token queue up on that lock, on one instance or several, and the second one reads
     * the blacklist only after the first has committed (then it gets 401) or rolled back (then it goes ahead). A locked
     * account, and a token issued for an older credentials version (the password changed since), are refused too.
     * Nothing is issued unless the revocation has been written. Every refusal is recorded (AUTH_TOKEN_REFRESH_REJECTED,
     * written on its own: this transaction rolls back); a refresh that succeeds is not, it happens every few minutes.
     */
    @Transactional
    public AuthTokenResponseDto refresh(String refreshToken) {
        TokenClaims claims = verifiedRefreshToken(refreshToken);
        User user = lockUser(ownerOf(claims.subject()));

        if (CustomUserDetailsService.isLocked(user)) {
            throw refreshRefused(RefreshRefusal.ACCOUNT_LOCKED, null, claims.subject(), user.getId());
        }
        if (tokenBlacklistService.isRevoked(refreshToken)) {
            throw refreshRefused(RefreshRefusal.REVOKED, null, claims.subject(), user.getId());
        }
        if (!user.hasCredentialsVersion(claims.credentialsVersion())) {
            throw refreshRefused(RefreshRefusal.OUTDATED, null, claims.subject(), user.getId());
        }
        tokenBlacklistService.revoke(refreshToken);

        log.info("Tokens refreshed, userId={}", user.getId());
        return issueTokens(user);
    }

    /** What a usable refresh token says. Anything else (missing, garbage, expired, an access token...) is refused. */
    private TokenClaims verifiedRefreshToken(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw refreshRefused(RefreshRefusal.NO_TOKEN, null, null, null);
        }
        try {
            return jwtUtil.parse(refreshToken, TokenType.REFRESH);
        } catch (JwtException | IllegalArgumentException e) {
            throw refreshRefused(RefreshRefusal.UNUSABLE_TOKEN, e.getClass().getSimpleName(), null, null);
        }
    }

    /** The account a verified token was issued to. A token whose account is gone is refused like any other. */
    private User ownerOf(String subject) {
        try {
            return userDetailsService.loadApplicationUser(subject);
        } catch (UsernameNotFoundException e) {
            throw refreshRefused(RefreshRefusal.UNKNOWN_SUBJECT, null, subject, null);
        }
    }

    /**
     * Logs and records a refused refresh and returns the one answer every refusal gets. The caller is not signed in:
     * the row names the subject of the token (signed by this application) only as the identity claimed, and the account
     * as the target when it was found. {@code detail} names the kind of an unusable token, never its content.
     */
    private InvalidTokenException refreshRefused(RefreshRefusal refusal, String detail, String subject, Long userId) {
        String reason = detail == null ? refusal.auditReason : refusal.auditReason + " (" + detail + ")";
        log.warn("Refresh refused: {}{}, userId={}", refusal.logReason, detail == null ? "" : " (" + detail + ")", userId);
        eventPublisher.publishEvent(SecurityAuditEvent.of(AuditAction.AUTH_TOKEN_REFRESH_REJECTED,
                AuditActor.unauthenticated(subject), userId, String.format(AUDIT_DESC_REFRESH_REJECTED, reason)));
        return new InvalidTokenException(MSG_REFRESH_TOKEN_INVALID);
    }

    /**
     * Locks the user's row until the end of the transaction and returns it as the database has it now. The copy read
     * earlier in this transaction is detached first: locking it in place would keep the password and the credentials
     * version it was read with, and whatever another request committed in between would be missed. Same idiom as the
     * wallet lock of TransactionService (a refresh would cascade to every transaction of the user).
     */
    private User lockUser(User user) {
        entityManager.detach(user);
        User locked = entityManager.find(User.class, user.getId(), LockModeType.PESSIMISTIC_WRITE);
        if (locked == null) {
            throw new UserNotFoundException(MSG_USER_NOT_FOUND);
        }
        return locked;
    }

    /**
     * Stores the new password and ends every session opened so far, on every device: the hash and credentials version
     * + 1 go into the row in ONE UPDATE, so they commit or roll back together. The UPDATE is guarded by the version the
     * caller locked. Under the lock it always matches; should it not, nothing has been written and the change is refused
     * instead of being applied on top of one it did not see. Neither column is updatable through the entity, which only
     * mirrors the new values so that the tokens issued next carry the new version.
     */
    private void replacePasswordAndEndAllSessions(User lockedUser, String newPassword) {
        String passwordHash = passwordEncoder.encode(newPassword);
        Integer lockedVersion = lockedUser.getCredentialsVersion();

        int updated = userRepository.updatePasswordAndEndSessions(lockedUser.getId(), passwordHash, lockedVersion);
        if (updated != ROWS_OF_ONE_USER) {
            log.error("Credentials left unchanged: the guarded UPDATE matched {} rows, userId={}, expectedVersion={}",
                    updated, lockedUser.getId(), lockedVersion);
            throw new CredentialsChangeConflictException(MSG_CREDENTIALS_CHANGED_MEANWHILE);
        }
        lockedUser.setPassword(passwordHash);
        lockedUser.setCredentialsVersion(lockedVersion + 1);
    }

    /** A new token pair carrying the credentials version the account has right now. */
    private AuthTokenResponseDto issueTokens(User user) {
        return AuthTokenResponseDto.builder()
                .token(jwtUtil.generateToken(user.getEmail(), user.getCredentialsVersion()))
                .refreshToken(jwtUtil.generateRefreshToken(user.getEmail(), user.getCredentialsVersion()))
                .build();
    }
}
