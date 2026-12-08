package com.haodaone.auth.controller;

import com.haodaone.auth.dto.ChangePasswordRequest;
import com.haodaone.auth.dto.ForgotPasswordRequest;
import com.haodaone.auth.dto.LoginRequest;
import com.haodaone.auth.dto.LoginResponse;
import com.haodaone.auth.dto.ResetPasswordRequest;
import com.haodaone.auth.dto.RefreshRequest;
import com.haodaone.auth.dto.RegisterRequest;
import com.haodaone.auth.service.AuthService;
import com.haodaone.auth.service.PasswordResetService;
import com.haodaone.auth.service.RegistrationService;
import com.haodaone.auth.service.VerificationService;
import com.haodaone.employee.repository.EmployeeRepository;
import com.haodaone.security.CustomUserPrincipal;
import com.haodaone.user.dto.UserDTO;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final RegistrationService registrationService;
    private final VerificationService verificationService;
    private final PasswordResetService passwordResetService;
    private final EmployeeRepository employeeRepository;
    private final com.haodaone.company.repository.CompanyRepository companyRepository;

    /** Optional setter injection keeps the public constructor (used directly by unit tests) unchanged. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.haodaone.auth.service.MfaService mfaService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.haodaone.privacy.service.LegalAcceptanceService legalAcceptanceService;

    public AuthController(AuthService authService, RegistrationService registrationService,
                          VerificationService verificationService, PasswordResetService passwordResetService,
                          EmployeeRepository employeeRepository,
                          com.haodaone.company.repository.CompanyRepository companyRepository) {
        this.authService = authService;
        this.registrationService = registrationService;
        this.verificationService = verificationService;
        this.passwordResetService = passwordResetService;
        this.employeeRepository = employeeRepository;
        this.companyRepository = companyRepository;
    }

    @GetMapping("/verify-email")
    public ResponseEntity<Map<String, String>> verifyEmail(@RequestParam(required = false) String token) {
        return ResponseEntity.ok(Map.of("status", verificationService.verify(token)));
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<Map<String, String>> requestPasswordReset(@Valid @RequestBody ForgotPasswordRequest request) {
        passwordResetService.requestReset(request.identifier());
        return ResponseEntity.accepted().body(Map.of(
                "message", "If an account matches that identifier, a reset link will be sent."));
    }

    @PostMapping("/reset-password")
    public ResponseEntity<Map<String, String>> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        passwordResetService.resetPassword(request.token(), request.password());
        return ResponseEntity.ok(Map.of("message", "Password reset successfully."));
    }

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest request, HttpServletRequest httpRequest) {
        return ResponseEntity.ok(authService.login(request, httpRequest));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.haodaone.attendance.passkey.PasskeyService passkeyService;

    public record PasskeyLoginRequest(String requestId, String response) { }

    /** Challenge for "Sign in with fingerprint / face" (no email needed; the device offers the saved sign-in). */
    @PostMapping("/passkey/options")
    public com.haodaone.attendance.passkey.PasskeyService.Ceremony passkeyOptions() {
        return passkeyService.startLogin();
    }

    @PostMapping("/passkey/login")
    public ResponseEntity<LoginResponse> passkeyLogin(@RequestBody PasskeyLoginRequest request, HttpServletRequest httpRequest) {
        var user = passkeyService.finishLogin(request == null ? null : request.requestId(), request == null ? null : request.response());
        if (user.isEmpty()) {
            authService.recordPasskeyFailure(httpRequest);
            throw new com.haodaone.common.exception.AuthenticationFailedException(
                    "Fingerprint / face sign-in could not be verified. Try again or use your password.");
        }
        return ResponseEntity.ok(authService.completePasskeyLogin(user.get(), httpRequest));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.haodaone.audit.repository.LoginHistoryRepository loginHistoryRepository;

    public record SignInEntry(java.time.LocalDateTime at, boolean success, String ipAddress, String device, String detail) { }

    /** The signed-in person's own last 10 sign-in attempts, so they can spot one that was not them. */
    @GetMapping("/sign-ins")
    @org.springframework.security.access.prepost.PreAuthorize("isAuthenticated()")
    public java.util.List<SignInEntry> mySignIns(@AuthenticationPrincipal CustomUserPrincipal principal) {
        var user = principal.getUser();
        return loginHistoryRepository.findOwn(user.getUsername(), user.getEmail() == null ? user.getUsername() : user.getEmail(),
                        org.springframework.data.domain.PageRequest.of(0, 10))
                .stream()
                .map(h -> new SignInEntry(h.getAttemptedAt(), h.isSuccess(), h.getIpAddress(), describeDevice(h.getUserAgent()),
                        h.isSuccess() ? null : friendlyFailure(h.getFailureReason())))
                .toList();
    }

    /** "Chrome on Android" style summary; never the raw user-agent. */
    static String describeDevice(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) return "Unknown device";
        String ua = userAgent.toLowerCase(java.util.Locale.ROOT);
        String os = ua.contains("android") ? "Android" : ua.contains("iphone") ? "iPhone" : ua.contains("ipad") ? "iPad"
                : ua.contains("windows") ? "Windows" : ua.contains("mac os") ? "Mac" : ua.contains("linux") ? "Linux" : null;
        String browser = ua.contains("edg/") ? "Edge" : ua.contains("opr/") ? "Opera" : ua.contains("chrome/") ? "Chrome"
                : ua.contains("firefox/") ? "Firefox" : ua.contains("safari/") ? "Safari" : null;
        if (browser == null && os == null) return "Unknown device";
        if (browser == null) return os;
        return os == null ? browser : browser + " on " + os;
    }

    private static String friendlyFailure(String reason) {
        if (reason == null) return "Failed";
        String r = reason.toLowerCase(java.util.Locale.ROOT);
        if (r.contains("password")) return "Wrong password";
        if (r.contains("code")) return "Wrong verification code";
        if (r.contains("locked")) return "Account locked";
        if (r.contains("passkey")) return "Fingerprint / face not verified";
        return "Failed";
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterRequest request, HttpServletRequest httpRequest) {
        Object response = registrationService.register(request, httpRequest);
        if (response instanceof LoginResponse loginResponse) {
            return ResponseEntity.status(201).body(loginResponse);
        }
        return ResponseEntity.status(201).body(response);
    }

    @PostMapping("/refresh")
    public ResponseEntity<LoginResponse> refresh(@Valid @RequestBody RefreshRequest request, HttpServletRequest httpRequest) {
        return ResponseEntity.ok(authService.refresh(request.getRefreshToken(), httpRequest));
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@Valid @RequestBody RefreshRequest request) {
        authService.logout(request.getRefreshToken());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/me")
    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public ResponseEntity<UserDTO> me(@AuthenticationPrincipal CustomUserPrincipal principal) {
        UserDTO dto = UserDTO.from(principal.getUser(), principal.getPermissionGrants());
        employeeRepository.findByUser_UsernameAndDeletedFalse(principal.getUsername())
            .or(() -> employeeRepository.findByEmailIgnoreCaseAndDeletedFalse(principal.getUser().getEmail()))
                .ifPresent(employee -> dto.setEmployeeId(employee.getId()));
        if (dto.getCompanyName() == null && dto.getCompanyId() != null) {
            companyRepository.findById(dto.getCompanyId()).ifPresent(company -> dto.setCompanyName(company.getName()));
        }
        if (mfaService != null) {
            mfaService.applyTo(dto, principal.getId());
        }
        if (passkeyService != null) {
            passkeyService.applyTo(dto, principal.getId());
        }
        if (legalAcceptanceService != null) {
            legalAcceptanceService.applyTo(dto, principal.getId());
        }
        return ResponseEntity.ok(dto);
    }

    @PostMapping("/change-password")
    public ResponseEntity<Map<String, Object>> changePassword(@AuthenticationPrincipal CustomUserPrincipal principal,
                                                                @Valid @RequestBody ChangePasswordRequest request,
                                                                HttpServletRequest httpRequest) {
        authService.changePassword(principal.getId(), request.getCurrentPassword(), request.getNewPassword());
        // Old sessions are revoked; give this (already two-factor verified) session a fresh token pair.
        LoginResponse session = authService.issueSessionAfterPasswordChange(principal.getId(), httpRequest);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("message", "Password changed successfully");
        if (session != null) {
            body.put("accessToken", session.getAccessToken());
            body.put("refreshToken", session.getRefreshToken());
            body.put("tokenType", session.getTokenType());
            body.put("user", session.getUser());
        }
        return ResponseEntity.ok(body);
    }
}
