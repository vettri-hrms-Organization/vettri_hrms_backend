package com.haodaone.attendance.passkey;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.cbor.CBORFactory;
import com.fasterxml.jackson.dataformat.cbor.CBORGenerator;
import com.haodaone.attendance.dto.AttendanceCheckInRequest;
import com.haodaone.attendance.entity.AttendanceSession;
import com.haodaone.attendance.entity.OfficeLocation;
import com.haodaone.attendance.repository.AttendanceSessionRepository;
import com.haodaone.attendance.repository.OfficeLocationRepository;
import com.haodaone.company.entity.Company;
import com.haodaone.company.repository.CompanyRepository;
import com.haodaone.employee.entity.Employee;
import com.haodaone.employee.repository.EmployeeRepository;
import com.haodaone.security.JwtService;
import com.haodaone.user.entity.Role;
import com.haodaone.user.entity.User;
import com.haodaone.user.repository.RoleRepository;
import com.haodaone.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verified check-in end to end: a software "phone" registers a passkey and signs check-in challenges exactly as a
 * real phone's fingerprint/face unlock would, and the server verifies the real signatures.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PasskeyCheckInFlowTest {

    private static final String RP_ID = "app.vettrihrms.in";
    private static final String ORIGIN = "https://app.vettrihrms.in";

    @Autowired private MockMvc mockMvc;
    @Autowired private CompanyRepository companyRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private EmployeeRepository employeeRepository;
    @Autowired private RoleRepository roleRepository;
    @Autowired private OfficeLocationRepository officeLocationRepository;
    @Autowired private AttendanceSessionRepository sessionRepository;
    @Autowired private JwtService jwtService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PasskeyService passkeyService;
    @Autowired private com.haodaone.config.DataSeeder dataSeeder;

    @Test
    void passkeyPolicyRequiresARegisteredPhoneAndAcceptsOnlyAValidSignature() throws Exception {
        Fixture f = fixture("PASSKEY", null);

        // Policy on, nothing sent: refused.
        checkIn(f, officeRequest(f.locationId()), "127.0.0.1")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("PASSKEY_REQUIRED"));
        mockMvc.perform(get("/api/attendance/passkeys/status").header("Authorization", f.bearer()))
                .andExpect(jsonPath("$.required").value(true)).andExpect(jsonPath("$.registered").value(false));

        SoftwarePhone phone = new SoftwarePhone();
        register(f, phone);
        mockMvc.perform(get("/api/attendance/passkeys/status").header("Authorization", f.bearer()))
                .andExpect(jsonPath("$.registered").value(true)).andExpect(jsonPath("$.devices[0].label").value("Test phone"));

        // A tampered signature is refused.
        JsonNode badOptions = checkInOptions(f);
        AttendanceCheckInRequest tampered = officeRequest(f.locationId());
        tampered.setPasskeyRequestId(badOptions.path("requestId").asText());
        tampered.setPasskeyResponse(phone.assert_(challenge(badOptions), true));
        checkIn(f, tampered, "127.0.0.1")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("PASSKEY_VERIFICATION_FAILED"));

        // A genuine signature checks in, and the session records how it was verified.
        JsonNode options = checkInOptions(f);
        AttendanceCheckInRequest good = officeRequest(f.locationId());
        good.setPasskeyRequestId(options.path("requestId").asText());
        good.setPasskeyResponse(phone.assert_(challenge(options), false));
        checkIn(f, good, "127.0.0.1").andExpect(status().isOk());
        assertThat(sessionRepository.findAll().stream().filter(s -> s.getEmployee().getId().equals(f.employeeId()))
                .map(AttendanceSession::getCheckInVerification)).containsExactly("PASSKEY");

        // A used challenge cannot be replayed: it was consumed by the successful check-in.
        User owner = employeeRepository.findById(f.employeeId()).orElseThrow().getUser();
        org.junit.jupiter.api.Assertions.assertThrows(com.haodaone.common.exception.BadRequestException.class,
                () -> passkeyService.verifyCheckIn(owner, good.getPasskeyRequestId(), good.getPasskeyResponse()));
    }

    @Test
    void signInWithFingerprintOrFaceNeedsNoPasswordOrEmailAndRejectsBadSignatures() throws Exception {
        Fixture f = fixture("LOCATION", null);
        SoftwarePhone phone = new SoftwarePhone();
        register(f, phone);

        // No email and no token: the phone offers its saved sign-in.
        JsonNode options = objectMapper.readTree(mockMvc.perform(post("/api/auth/passkey/options"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        JsonNode publicKey = objectMapper.readTree(options.path("options").asText()).path("publicKey");
        assertThat(publicKey.path("allowCredentials").size()).isZero();
        assertThat(publicKey.path("userVerification").asText()).isEqualTo("required");

        mockMvc.perform(post("/api/auth/passkey/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "requestId", options.path("requestId").asText(),
                                "response", phone.assert_(publicKey.path("challenge").asText(), true)))))
                .andExpect(status().isUnauthorized());

        JsonNode fresh = objectMapper.readTree(mockMvc.perform(post("/api/auth/passkey/options"))
                .andReturn().getResponse().getContentAsString());
        String challenge = objectMapper.readTree(fresh.path("options").asText()).path("publicKey").path("challenge").asText();
        mockMvc.perform(post("/api/auth/passkey/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "requestId", fresh.path("requestId").asText(),
                                "response", phone.assert_(challenge, false)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty())
                .andExpect(jsonPath("$.user.username").value(org.hamcrest.Matchers.startsWith("passkey-")));

        // A removed device can no longer sign in.
        Long deviceId = objectMapper.readTree(mockMvc.perform(get("/api/attendance/passkeys/status").header("Authorization", f.bearer()))
                .andReturn().getResponse().getContentAsString()).path("devices").get(0).path("id").asLong();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/attendance/passkeys/" + deviceId)
                .header("Authorization", f.bearer())).andExpect(status().isNoContent());
        JsonNode again = objectMapper.readTree(mockMvc.perform(post("/api/auth/passkey/options"))
                .andReturn().getResponse().getContentAsString());
        String againChallenge = objectMapper.readTree(again.path("options").asText()).path("publicKey").path("challenge").asText();
        mockMvc.perform(post("/api/auth/passkey/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "requestId", again.path("requestId").asText(),
                                "response", phone.assert_(againChallenge, false)))))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void requiredForAdminsAsksAdminsToRegisterButNeverEmployees() throws Exception {
        Fixture admin = fixture("LOCATION", null, "COMPANY_ADMIN", "REQUIRED_ADMINS");
        mockMvc.perform(get("/api/auth/me").header("Authorization", admin.bearer()))
                .andExpect(jsonPath("$.passkeyEnrollmentRequired").value(true));
        // Password sign-in still works (backup) and carries the same flag.
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", admin.username(), "password", "password"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user.passkeyEnrollmentRequired").value(true));

        register(admin, new SoftwarePhone());
        mockMvc.perform(get("/api/auth/me").header("Authorization", admin.bearer()))
                .andExpect(jsonPath("$.passkeyEnrollmentRequired").value(false));

        Fixture employee = fixture("LOCATION", null, "EMPLOYEE", "REQUIRED_ADMINS");
        mockMvc.perform(get("/api/auth/me").header("Authorization", employee.bearer()))
                .andExpect(jsonPath("$.passkeyEnrollmentRequired").value(false));

        // Admins change the policy; employees cannot.
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/attendance/passkeys/policy")
                        .header("Authorization", employee.bearer()).contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"OPTIONAL\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/attendance/passkeys/policy")
                        .header("Authorization", admin.bearer()).contentType(MediaType.APPLICATION_JSON).content("{\"policy\":\"OPTIONAL\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.policy").value("OPTIONAL"));
    }

    @Test
    void hrCanSeeAndRemoveAnEmployeesLostPhone() throws Exception {
        Fixture employee = fixture("LOCATION", null);
        register(employee, new SoftwarePhone());
        Fixture hr = fixture("LOCATION", null, "HR_ADMIN", "OPTIONAL");
        // Different company: HR of another company cannot see this employee's devices.
        mockMvc.perform(get("/api/attendance/passkeys/employee/" + employee.employeeId()).header("Authorization", hr.bearer()))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/attendance/passkeys/employee/" + employee.employeeId()).header("Authorization", employee.bearer()))
                .andExpect(status().isForbidden());

        // HR of the same company lists and removes it; the phone then can no longer check in or sign in.
        String sameCompanyHr = bearerFor(employee.companyId(), "HR_ADMIN");
        String body = mockMvc.perform(get("/api/attendance/passkeys/employee/" + employee.employeeId()).header("Authorization", sameCompanyHr))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andReturn().getResponse().getContentAsString();
        long deviceId = objectMapper.readTree(body).get(0).path("id").asLong();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/attendance/passkeys/employee/" + employee.employeeId() + "/" + deviceId)
                        .header("Authorization", sameCompanyHr))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/attendance/passkeys/status").header("Authorization", employee.bearer()))
                .andExpect(jsonPath("$.registered").value(false));
    }

    private String bearerFor(Long companyId, String roleName) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Role role = roleRepository.findByName(roleName).orElseThrow();
        User user = new User();
        user.setUsername(roleName.toLowerCase() + "-" + suffix + "@acme.test");
        user.setEmail(roleName.toLowerCase() + "-" + suffix + "@acme.test");
        user.setFullName("HR Tester");
        user.setPasswordHash(passwordEncoder.encode("password"));
        user.setActive(true);
        user.setAccountStatus("ACTIVE");
        user.setCompany(companyRepository.findById(companyId).orElseThrow());
        user.setRoles(Set.of(role));
        user = userRepository.save(user);
        return "Bearer " + jwtService.generateAccessToken(user.getUsername(), List.of(roleName));
    }

    @Test
    void recentSignInsShowOnlyMyOwnAttemptsInPlainWords() throws Exception {
        Fixture me = fixture("LOCATION", null);
        Fixture other = fixture("LOCATION", null);
        String myName = me.username();
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
                        .content(objectMapper.writeValueAsString(Map.of("username", myName, "password", "wrong-password"))))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", myName, "password", "password"))))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/auth/sign-ins").header("Authorization", me.bearer()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].success").value(true))
                .andExpect(jsonPath("$[1].success").value(false))
                .andExpect(jsonPath("$[1].detail").value("Wrong password"))
                .andExpect(jsonPath("$[1].device").value("Chrome on Android"));
        mockMvc.perform(get("/api/auth/sign-ins").header("Authorization", other.bearer()))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void officeNetworkRuleOnlyAcceptsCheckInsFromTheOfficeConnection() throws Exception {
        Fixture f = fixture("LOCATION", "49.36.12.0/24");
        checkIn(f, officeRequest(f.locationId()), "100.64.1.9")
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("OFFICE_NETWORK_REQUIRED"));
        checkIn(f, officeRequest(f.locationId()), "49.36.12.77").andExpect(status().isOk());
        assertThat(sessionRepository.findAll().stream().filter(s -> s.getEmployee().getId().equals(f.employeeId()))
                .map(AttendanceSession::getCheckInVerification)).containsExactly("NETWORK");
    }

    @Test
    void networkMatcherHandlesSingleIpsRangesAndTypos() {
        assertThat(NetworkMatcher.matches("49.36.12.77", "49.36.12.0/24")).isTrue();
        assertThat(NetworkMatcher.matches("49.36.13.1", "49.36.12.0/24, 10.0.0.5")).isFalse();
        assertThat(NetworkMatcher.matches("10.0.0.5", "49.36.12.0/24, 10.0.0.5")).isTrue();
        assertThat(NetworkMatcher.matches("2001:db8::1", "2001:db8::/32")).isTrue();
        assertThat(NetworkMatcher.matches("1.2.3.4", "")).isTrue();
        assertThat(NetworkMatcher.normalize(" 49.36.12.0/24 ,10.0.0.5 ")).isEqualTo("49.36.12.0/24, 10.0.0.5");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> NetworkMatcher.normalize("office-wifi"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> NetworkMatcher.normalize("10.0.0.0/40"));
    }

    // ------------------------------------------------------------------ helpers

    private void register(Fixture f, SoftwarePhone phone) throws Exception {
        String body = mockMvc.perform(post("/api/attendance/passkeys/register/options").header("Authorization", f.bearer()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode ceremony = objectMapper.readTree(body);
        JsonNode publicKey = objectMapper.readTree(ceremony.path("options").asText()).path("publicKey");
        assertThat(publicKey.path("authenticatorSelection").path("userVerification").asText()).isEqualTo("required");
        phone.userHandle = publicKey.path("user").path("id").asText();
        String response = phone.create(publicKey.path("challenge").asText());
        mockMvc.perform(post("/api/attendance/passkeys/register").header("Authorization", f.bearer())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "requestId", ceremony.path("requestId").asText(), "response", response, "label", "Test phone"))))
                .andExpect(status().isOk());
    }

    private JsonNode checkInOptions(Fixture f) throws Exception {
        return objectMapper.readTree(mockMvc.perform(post("/api/attendance/passkeys/check-in/options").header("Authorization", f.bearer()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private String challenge(JsonNode ceremony) throws Exception {
        return objectMapper.readTree(ceremony.path("options").asText()).path("publicKey").path("challenge").asText();
    }

    private org.springframework.test.web.servlet.ResultActions checkIn(Fixture f, AttendanceCheckInRequest request, String ip) throws Exception {
        return mockMvc.perform(post("/api/attendance/check-in")
                .header("Authorization", f.bearer())
                .with(r -> { r.setRemoteAddr(ip); return r; })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(request)));
    }

    private AttendanceCheckInRequest officeRequest(Long locationId) {
        AttendanceCheckInRequest req = new AttendanceCheckInRequest();
        req.setLatitude(13.0829);
        req.setLongitude(80.2709);
        req.setAccuracy(12.0);
        req.setTimestamp(System.currentTimeMillis());
        req.setSource("MOBILE");
        req.setOfficeLocationId(locationId);
        return req;
    }

    private record Fixture(String bearer, Long locationId, Long employeeId, String username, Long companyId) { }

    private Fixture fixture(String verification, String networks) {
        return fixture(verification, networks, "EMPLOYEE", "OPTIONAL");
    }

    private Fixture fixture(String verification, String networks, String roleName, String signInPolicy) {
        dataSeeder.run();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Company company = new Company();
        company.setName("Passkey Co " + suffix);
        company.setAttendanceMethod("WEB_APP_ONLY");
        company.setCheckInVerification(verification);
        company.setPasskeySignInPolicy(signInPolicy);
        company = companyRepository.save(company);

        Role employeeRole = roleRepository.findByName(roleName).orElseThrow();
        User user = new User();
        user.setUsername("passkey-" + suffix + "@acme.test");
        user.setEmail("passkey-" + suffix + "@acme.test");
        user.setFullName("Passkey Tester");
        user.setActive(true);
        user.setAccountStatus("ACTIVE");
        user.setPasswordHash(passwordEncoder.encode("password"));
        user.setCompany(company);
        user.setRoles(Set.of(employeeRole));
        user = userRepository.save(user);

        Employee employee = new Employee();
        employee.setEmployeeCode("P-" + suffix);
        employee.setFirstName("Passkey");
        employee.setLastName("Tester");
        employee.setEmail("passkey-emp-" + suffix + "@acme.test");
        employee.setDateOfJoining(java.time.LocalDate.now());
        employee.setCompany(company);
        employee.setUser(user);
        employee.setStatus("Active");
        employee = employeeRepository.save(employee);

        OfficeLocation location = new OfficeLocation();
        location.setCompany(company);
        location.setName("HQ");
        location.setAddress("HQ Main");
        location.setLatitude(13.0827);
        location.setLongitude(80.2707);
        location.setAllowedRadiusMeters(150);
        location.setActive(true);
        location.setAllowedNetworks(networks);
        officeLocationRepository.save(location);

        String token = jwtService.generateAccessToken(user.getUsername(), List.of(employeeRole.getName()));
        return new Fixture("Bearer " + token, location.getId(), employee.getId(), user.getUsername(), company.getId());
    }

    /** A minimal WebAuthn platform authenticator with an ES256 key, "none" attestation and user verification. */
    private final class SoftwarePhone {
        private final KeyPair keys;
        private final byte[] credentialId = new byte[16];
        private int counter = 0;
        String userHandle;

        SoftwarePhone() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            keys = generator.generateKeyPair();
            new java.security.SecureRandom().nextBytes(credentialId);
        }

        String create(String challenge) throws Exception {
            byte[] clientData = clientData("webauthn.create", challenge);
            ByteArrayOutputStream authData = new ByteArrayOutputStream();
            authData.write(sha256(RP_ID.getBytes(StandardCharsets.UTF_8)));
            authData.write(0x45); // user present + user verified + attested credential data
            authData.write(ByteBuffer.allocate(4).putInt(counter).array());
            authData.write(new byte[16]); // AAGUID
            authData.write(ByteBuffer.allocate(2).putShort((short) credentialId.length).array());
            authData.write(credentialId);
            authData.write(coseKey());

            ByteArrayOutputStream attestation = new ByteArrayOutputStream();
            try (CBORGenerator cbor = new CBORFactory().createGenerator(attestation)) {
                cbor.writeStartObject();
                cbor.writeStringField("fmt", "none");
                cbor.writeFieldName("attStmt");
                cbor.writeStartObject();
                cbor.writeEndObject();
                cbor.writeFieldName("authData");
                cbor.writeBinary(authData.toByteArray());
                cbor.writeEndObject();
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("attestationObject", b64(attestation.toByteArray()));
            response.put("clientDataJSON", b64(clientData));
            response.put("transports", List.of("internal"));
            return credential(response);
        }

        String assert_(String challenge, boolean tamper) throws Exception {
            counter++;
            byte[] clientData = clientData("webauthn.get", challenge);
            ByteArrayOutputStream authData = new ByteArrayOutputStream();
            authData.write(sha256(RP_ID.getBytes(StandardCharsets.UTF_8)));
            authData.write(0x05); // user present + user verified
            authData.write(ByteBuffer.allocate(4).putInt(counter).array());
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(keys.getPrivate());
            signer.update(authData.toByteArray());
            signer.update(sha256(clientData));
            byte[] signature = signer.sign();
            if (tamper) signature[signature.length - 1] ^= 0x01;
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("authenticatorData", b64(authData.toByteArray()));
            response.put("clientDataJSON", b64(clientData));
            response.put("signature", b64(signature));
            if (userHandle != null) response.put("userHandle", userHandle);
            return credential(response);
        }

        private String credential(Map<String, Object> response) throws Exception {
            Map<String, Object> credential = new LinkedHashMap<>();
            credential.put("type", "public-key");
            credential.put("id", b64(credentialId));
            credential.put("rawId", b64(credentialId));
            credential.put("response", response);
            credential.put("clientExtensionResults", Map.of());
            return objectMapper.writeValueAsString(credential);
        }

        private byte[] clientData(String type, String challenge) throws Exception {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("type", type);
            data.put("challenge", challenge);
            data.put("origin", ORIGIN);
            data.put("crossOrigin", false);
            return objectMapper.writeValueAsBytes(data);
        }

        private byte[] coseKey() throws Exception {
            ECPublicKey pub = (ECPublicKey) keys.getPublic();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (CBORGenerator cbor = new CBORFactory().createGenerator(out)) {
                cbor.writeStartObject();
                cbor.writeFieldId(1); cbor.writeNumber(2);   // kty: EC2
                cbor.writeFieldId(3); cbor.writeNumber(-7);  // alg: ES256
                cbor.writeFieldId(-1); cbor.writeNumber(1);  // crv: P-256
                cbor.writeFieldId(-2); cbor.writeBinary(fixed(pub.getW().getAffineX()));
                cbor.writeFieldId(-3); cbor.writeBinary(fixed(pub.getW().getAffineY()));
                cbor.writeEndObject();
            }
            return out.toByteArray();
        }

        private byte[] fixed(BigInteger value) {
            byte[] raw = value.toByteArray();
            byte[] out = new byte[32];
            int copy = Math.min(raw.length, 32);
            System.arraycopy(raw, raw.length - copy, out, 32 - copy, copy);
            return out;
        }
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static String b64(byte[] data) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }
}
