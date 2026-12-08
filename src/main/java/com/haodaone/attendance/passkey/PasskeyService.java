package com.haodaone.attendance.passkey;

import com.haodaone.common.exception.BadRequestException;
import com.haodaone.company.entity.Company;
import com.haodaone.employee.repository.EmployeeRepository;
import com.haodaone.user.entity.User;
import com.haodaone.user.repository.UserRepository;
import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.CredentialRepository;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AuthenticatorAttachment;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredential;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;
import com.yubico.webauthn.data.RelyingPartyIdentity;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;
import com.yubico.webauthn.data.exception.Base64UrlException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Verified check-in with passkeys: the employee's phone proves "this is me" with its own fingerprint or face unlock
 * and signs a one-time challenge; Vettri checks the signature against the public key saved when the phone was
 * registered. No biometric data reaches Vettri. Ceremonies (challenges) live in memory for 5 minutes.
 */
@Service
public class PasskeyService {
    private static final Logger log = LoggerFactory.getLogger(PasskeyService.class);
    private static final long CEREMONY_SECONDS = 300;
    private static final long BROWSER_TIMEOUT_MS = 120_000L;
    private static final int MAX_DEVICES = 5;
    public static final String POLICY_PASSKEY = "PASSKEY";
    public static final String POLICY_LOCATION = "LOCATION";

    public record DeviceView(Long id, String label, LocalDateTime createdAt, LocalDateTime lastUsedAt) { }
    public record Status(boolean required, boolean registered, List<DeviceView> devices) { }
    public record Ceremony(String requestId, String options) { }

    private record Pending(String type, Long userId, String requestJson, Instant expiresAt) { }

    private final EmployeePasskeyRepository passkeys;
    private final UserRepository users;
    private final EmployeeRepository employees;
    private final Clock clock;
    private final RelyingParty relyingParty;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public PasskeyService(EmployeePasskeyRepository passkeys, UserRepository users, EmployeeRepository employees, Clock clock,
                          @Value("${app.frontend-url:https://app.vettrihrms.in}") String frontendUrl,
                          @Value("${app.passkey.rp-id:}") String rpId,
                          @Value("${app.passkey.origins:}") String extraOrigins) {
        this.passkeys = passkeys;
        this.users = users;
        this.employees = employees;
        this.clock = clock;
        URI frontend = URI.create(frontendUrl.trim());
        String id = rpId == null || rpId.isBlank() ? frontend.getHost() : rpId.trim();
        Set<String> origins = new LinkedHashSet<>();
        origins.add(frontend.getScheme() + "://" + frontend.getAuthority());
        if (extraOrigins != null) {
            Arrays.stream(extraOrigins.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(origins::add);
        }
        this.relyingParty = RelyingParty.builder()
                .identity(RelyingPartyIdentity.builder().id(id).name("Vettri HRMS").build())
                .credentialRepository(new Repository())
                .origins(origins)
                .build();
    }

    // ------------------------------------------------------------------ employee self-service

    @Transactional(readOnly = true)
    public Status status() {
        User me = me();
        return new Status(requiresPasskey(me.getCompany()), !active(me.getId()).isEmpty(), devices(me.getId()));
    }

    @Transactional(readOnly = true)
    public Ceremony startRegistration() {
        User me = me();
        if (active(me.getId()).size() >= MAX_DEVICES) {
            throw new BadRequestException("You already have " + MAX_DEVICES + " registered devices. Remove one first.");
        }
        PublicKeyCredentialCreationOptions options = relyingParty.startRegistration(StartRegistrationOptions.builder()
                .user(UserIdentity.builder()
                        .name(me.getUsername())
                        .displayName(me.getFullName() == null || me.getFullName().isBlank() ? me.getUsername() : me.getFullName())
                        .id(userHandle(me.getId()))
                        .build())
                .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                        .authenticatorAttachment(AuthenticatorAttachment.PLATFORM)
                        // Discoverable, so "Sign in with fingerprint / face" works without typing an email.
                        .residentKey(ResidentKeyRequirement.PREFERRED)
                        .userVerification(UserVerificationRequirement.REQUIRED)
                        .build())
                .timeout(BROWSER_TIMEOUT_MS)
                .build());
        try {
            return remember("REGISTER", me.getId(), options.toJson(), options.toCredentialsCreateJson());
        } catch (Exception ex) {
            throw new BadRequestException("Could not start device registration.");
        }
    }

    @Transactional
    public DeviceView finishRegistration(String requestId, String responseJson, String label) {
        User me = me();
        Pending ceremony = take(requestId, "REGISTER", me.getId());
        try {
            PublicKeyCredentialCreationOptions request = PublicKeyCredentialCreationOptions.fromJson(ceremony.requestJson());
            RegistrationResult result = relyingParty.finishRegistration(FinishRegistrationOptions.builder()
                    .request(request)
                    .response(PublicKeyCredential.parseRegistrationResponseJson(responseJson))
                    .build());
            if (!result.isUserVerified()) throw new BadRequestException("Fingerprint or face unlock is required.");
            EmployeePasskey passkey = new EmployeePasskey();
            passkey.setCompanyId(me.getCompany().getId());
            passkey.setUserId(me.getId());
            passkey.setCredentialId(result.getKeyId().getId().getBase64Url());
            passkey.setUserHandle(request.getUser().getId().getBase64Url());
            passkey.setPublicKeyCose(result.getPublicKeyCose().getBase64Url());
            passkey.setSignCount(result.getSignatureCount());
            passkey.setDeviceLabel(label == null || label.isBlank() ? "This device" : label.trim().substring(0, Math.min(120, label.trim().length())));
            passkey.setCreatedAt(LocalDateTime.now(clock));
            return view(passkeys.save(passkey));
        } catch (BadRequestException ex) {
            throw ex;
        } catch (Exception ex) {
            log.info("Passkey registration rejected ({})", ex.getClass().getSimpleName());
            throw new BadRequestException("This device could not be registered. Please try again.");
        }
    }

    @Transactional
    public void revokeMine(Long passkeyId) {
        User me = me();
        EmployeePasskey passkey = passkeys.findById(passkeyId)
                .filter(p -> p.getUserId().equals(me.getId()))
                .orElseThrow(() -> new BadRequestException("Device not found."));
        revoke(passkey);
    }

    // ------------------------------------------------------------------ check-in

    @Transactional(readOnly = true)
    public Ceremony startCheckIn() {
        User me = me();
        if (active(me.getId()).isEmpty()) throw new BadRequestException("PASSKEY_NOT_REGISTERED");
        AssertionRequest request = relyingParty.startAssertion(StartAssertionOptions.builder()
                .username(me.getUsername())
                .userVerification(UserVerificationRequirement.REQUIRED)
                .timeout(BROWSER_TIMEOUT_MS)
                .build());
        try {
            return remember("CHECK_IN", me.getId(), request.toJson(), request.toCredentialsGetJson());
        } catch (Exception ex) {
            throw new BadRequestException("Could not start verification.");
        }
    }

    /** Verifies a check-in signature for this user; throws PASSKEY_VERIFICATION_FAILED on any problem. */
    @Transactional
    public void verifyCheckIn(User user, String requestId, String responseJson) {
        if (requestId == null || requestId.isBlank() || responseJson == null || responseJson.isBlank()) {
            throw new BadRequestException("PASSKEY_REQUIRED");
        }
        Pending ceremony = take(requestId, "CHECK_IN", user.getId());
        try {
            AssertionResult result = relyingParty.finishAssertion(FinishAssertionOptions.builder()
                    .request(AssertionRequest.fromJson(ceremony.requestJson()))
                    .response(PublicKeyCredential.parseAssertionResponseJson(responseJson))
                    .build());
            if (!result.isSuccess() || !result.isUserVerified()) throw new IllegalStateException("not verified");
            EmployeePasskey passkey = passkeys.findByCredentialId(result.getCredential().getCredentialId().getBase64Url())
                    .filter(p -> p.getUserId().equals(user.getId()) && p.isActive())
                    .orElseThrow(() -> new IllegalStateException("unknown credential"));
            passkey.setSignCount(result.getSignatureCount());
            passkey.setLastUsedAt(LocalDateTime.now(clock));
            passkeys.save(passkey);
        } catch (Exception ex) {
            log.info("Passkey check-in rejected ({})", ex.getClass().getSimpleName());
            throw new BadRequestException("PASSKEY_VERIFICATION_FAILED");
        }
    }

    // ------------------------------------------------------------------ sign-in (no password)

    /**
     * Challenge for "Sign in with fingerprint / face". No email is asked for: the device offers the person's own
     * saved sign-in, so the response never reveals whether an account exists.
     */
    public Ceremony startLogin() {
        AssertionRequest request = relyingParty.startAssertion(StartAssertionOptions.builder()
                .userVerification(UserVerificationRequirement.REQUIRED)
                .timeout(BROWSER_TIMEOUT_MS)
                .build());
        try {
            return remember("LOGIN", null, request.toJson(), request.toCredentialsGetJson());
        } catch (Exception ex) {
            throw new BadRequestException("Could not start sign-in.");
        }
    }

    /** Verifies the device's signature and returns the signed-in user, or empty when it is not valid. */
    @Transactional
    public Optional<User> finishLogin(String requestId, String responseJson) {
        if (requestId == null || responseJson == null || responseJson.isBlank()) return Optional.empty();
        Pending ceremony;
        try {
            ceremony = take(requestId, "LOGIN", null);
        } catch (BadRequestException expired) {
            return Optional.empty();
        }
        try {
            AssertionResult result = relyingParty.finishAssertion(FinishAssertionOptions.builder()
                    .request(AssertionRequest.fromJson(ceremony.requestJson()))
                    .response(PublicKeyCredential.parseAssertionResponseJson(responseJson))
                    .build());
            if (!result.isSuccess() || !result.isUserVerified()) return Optional.empty();
            EmployeePasskey passkey = passkeys.findByCredentialId(result.getCredential().getCredentialId().getBase64Url())
                    .filter(EmployeePasskey::isActive)
                    .orElse(null);
            if (passkey == null) return Optional.empty();
            Optional<User> user = users.findById(passkey.getUserId()).filter(u -> !u.isDeleted());
            if (user.isEmpty()) return Optional.empty();
            passkey.setSignCount(result.getSignatureCount());
            passkey.setLastUsedAt(LocalDateTime.now(clock));
            passkeys.save(passkey);
            return user;
        } catch (Exception ex) {
            log.info("Passkey sign-in rejected ({})", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------ sign-in policy (V73)

    public static final String SIGN_IN_OPTIONAL = "OPTIONAL";
    public static final String SIGN_IN_REQUIRED_ADMINS = "REQUIRED_ADMINS";

    @org.springframework.beans.factory.annotation.Autowired
    private com.haodaone.auth.service.MfaService mfaService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.haodaone.company.repository.CompanyRepository companies;

    /** For /me, outside a transaction: reloads the user so roles can be read. */
    @Transactional(readOnly = true)
    public void applyTo(com.haodaone.user.dto.UserDTO dto, Long userId) {
        if (dto == null || userId == null) return;
        users.findById(userId).ifPresent(user -> applyTo(dto, user));
    }

    /**
     * Sets passkeyEnrollmentRequired: the company requires fingerprint / face for HR and admins, this person is
     * one, and they have no registered device yet. Their password keeps working; the app asks them to register.
     */
    public void applyTo(com.haodaone.user.dto.UserDTO dto, User user) {
        if (dto == null || user == null || user.getId() == null || user.getCompany() == null) return;
        boolean policyOn = SIGN_IN_REQUIRED_ADMINS.equals(user.getCompany().getPasskeySignInPolicy());
        boolean platformStaff = user.getRoles().stream().anyMatch(r -> "SUPER_ADMIN".equals(r.getName()));
        dto.setPasskeyEnrollmentRequired(policyOn && !platformStaff && mfaService.isAdminUser(user) && active(user.getId()).isEmpty());
    }

    @Transactional(readOnly = true)
    public String signInPolicy(Long companyId) {
        if (companyId == null) return SIGN_IN_OPTIONAL;
        return companies.findById(companyId).map(Company::getPasskeySignInPolicy).orElse(SIGN_IN_OPTIONAL);
    }

    @Transactional
    public String updateSignInPolicy(Long companyId, String policy) {
        if (companyId == null) throw new BadRequestException("Select a company first.");
        String value = policy == null ? "" : policy.trim().toUpperCase(java.util.Locale.ROOT);
        if (!SIGN_IN_OPTIONAL.equals(value) && !SIGN_IN_REQUIRED_ADMINS.equals(value)) {
            throw new BadRequestException("Policy must be OPTIONAL or REQUIRED_ADMINS.");
        }
        Company company = companies.findById(companyId).orElseThrow(() -> new BadRequestException("Company not found."));
        company.setPasskeySignInPolicy(value);
        companies.save(company);
        return value;
    }

    public static boolean requiresPasskey(Company company) {
        return company != null && POLICY_PASSKEY.equalsIgnoreCase(company.getCheckInVerification());
    }

    // ------------------------------------------------------------------ HR

    @Transactional(readOnly = true)
    public List<DeviceView> devicesForEmployee(Long employeeId, Long companyId) {
        return devices(userOfEmployee(employeeId, companyId).getId());
    }

    @Transactional
    public void revokeForEmployee(Long employeeId, Long companyId, Long passkeyId) {
        User user = userOfEmployee(employeeId, companyId);
        EmployeePasskey passkey = passkeys.findById(passkeyId)
                .filter(p -> p.getUserId().equals(user.getId()))
                .orElseThrow(() -> new BadRequestException("Device not found."));
        revoke(passkey);
    }

    // ------------------------------------------------------------------ helpers

    private User userOfEmployee(Long employeeId, Long companyId) {
        var employee = employees.findByIdAndCompany_IdAndDeletedFalse(employeeId, companyId)
                .orElseThrow(() -> new BadRequestException("Employee not found in this company."));
        if (employee.getUser() == null) throw new BadRequestException("This employee has no login yet.");
        return employee.getUser();
    }

    private void revoke(EmployeePasskey passkey) {
        if (passkey.getRevokedAt() == null) {
            passkey.setRevokedAt(LocalDateTime.now(clock));
            passkeys.save(passkey);
        }
    }

    private List<EmployeePasskey> active(Long userId) {
        return passkeys.findAllByUserIdAndRevokedAtIsNullOrderByCreatedAtDesc(userId);
    }

    private List<DeviceView> devices(Long userId) {
        return active(userId).stream().map(PasskeyService::view).toList();
    }

    private static DeviceView view(EmployeePasskey p) {
        return new DeviceView(p.getId(), p.getDeviceLabel(), p.getCreatedAt(), p.getLastUsedAt());
    }

    /** Stable random handle per user (no personal data), reused across their devices. */
    private ByteArray userHandle(Long userId) {
        Optional<EmployeePasskey> existing = passkeys.findFirstByUserIdOrderByCreatedAtAsc(userId);
        if (existing.isPresent()) {
            try {
                return ByteArray.fromBase64Url(existing.get().getUserHandle());
            } catch (Base64UrlException ignored) {
                // fall through to a new handle
            }
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return new ByteArray(bytes);
    }

    private Ceremony remember(String type, Long userId, String requestJson, String browserOptions) {
        Instant now = clock.instant();
        pending.entrySet().removeIf(e -> e.getValue().expiresAt().isBefore(now));
        String id = UUID.randomUUID().toString();
        pending.put(id, new Pending(type, userId, requestJson, now.plusSeconds(CEREMONY_SECONDS)));
        return new Ceremony(id, browserOptions);
    }

    private Pending take(String requestId, String type, Long userId) {
        Pending ceremony = requestId == null ? null : pending.remove(requestId);
        if (ceremony == null || !ceremony.type().equals(type) || !java.util.Objects.equals(ceremony.userId(), userId)
                || ceremony.expiresAt().isBefore(clock.instant())) {
            throw new BadRequestException("PASSKEY_EXPIRED");
        }
        return ceremony;
    }

    private User me() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null) throw new BadRequestException("Authentication required");
        User user = users.findByUsernameAndDeletedFalse(auth.getName())
                .orElseThrow(() -> new BadRequestException("Authentication required"));
        if (user.getCompany() == null) throw new BadRequestException("Company context is required");
        return user;
    }

    /** Lookups the WebAuthn library needs; only active (not removed) devices count. */
    private final class Repository implements CredentialRepository {
        @Override
        public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username) {
            return users.findByUsernameAndDeletedFalse(username)
                    .map(u -> active(u.getId()).stream()
                            .map(p -> PublicKeyCredentialDescriptor.builder().id(bytes(p.getCredentialId())).build())
                            .collect(Collectors.toSet()))
                    .orElse(Set.of());
        }

        @Override
        public Optional<ByteArray> getUserHandleForUsername(String username) {
            return users.findByUsernameAndDeletedFalse(username)
                    .flatMap(u -> passkeys.findFirstByUserIdOrderByCreatedAtAsc(u.getId()))
                    .map(p -> bytes(p.getUserHandle()));
        }

        @Override
        public Optional<String> getUsernameForUserHandle(ByteArray userHandle) {
            return passkeys.findAllByUserHandle(userHandle.getBase64Url()).stream().findFirst()
                    .flatMap(p -> users.findById(p.getUserId()))
                    .map(User::getUsername);
        }

        @Override
        public Optional<RegisteredCredential> lookup(ByteArray credentialId, ByteArray userHandle) {
            return passkeys.findAllByCredentialIdAndRevokedAtIsNull(credentialId.getBase64Url()).stream()
                    .filter(p -> p.getUserHandle().equals(userHandle.getBase64Url()))
                    .findFirst()
                    .map(PasskeyService::credential);
        }

        @Override
        public Set<RegisteredCredential> lookupAll(ByteArray credentialId) {
            return passkeys.findAllByCredentialIdAndRevokedAtIsNull(credentialId.getBase64Url()).stream()
                    .map(PasskeyService::credential)
                    .collect(Collectors.toSet());
        }
    }

    private static RegisteredCredential credential(EmployeePasskey p) {
        return RegisteredCredential.builder()
                .credentialId(bytes(p.getCredentialId()))
                .userHandle(bytes(p.getUserHandle()))
                .publicKeyCose(bytes(p.getPublicKeyCose()))
                .signatureCount(p.getSignCount())
                .build();
    }

    private static ByteArray bytes(String base64Url) {
        try {
            return ByteArray.fromBase64Url(base64Url);
        } catch (Base64UrlException ex) {
            throw new IllegalStateException("Corrupt passkey record", ex);
        }
    }
}
