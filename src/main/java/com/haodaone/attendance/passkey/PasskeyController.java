package com.haodaone.attendance.passkey;

import com.haodaone.tenant.TenantContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Phone fingerprint / face unlock ("passkey") registration and check-in verification. */
@RestController
@RequestMapping("/api/attendance/passkeys")
public class PasskeyController {

    private final PasskeyService service;

    public PasskeyController(PasskeyService service) {
        this.service = service;
    }

    public record FinishRegistrationRequest(String requestId, String response, String label) { }

    /** Whether the company requires verified check-in and which devices this person has registered. */
    @GetMapping("/status")
    @PreAuthorize("isAuthenticated()")
    public PasskeyService.Status status() {
        return service.status();
    }

    @PostMapping("/register/options")
    // Any signed-in person: the same registered device is used for sign-in, not only attendance.
    @PreAuthorize("isAuthenticated()")
    public PasskeyService.Ceremony startRegistration() {
        return service.startRegistration();
    }

    @PostMapping("/register")
    @PreAuthorize("isAuthenticated()")
    public PasskeyService.DeviceView finishRegistration(@RequestBody FinishRegistrationRequest request) {
        return service.finishRegistration(request.requestId(), request.response(), request.label());
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("isAuthenticated()")
    public ResponseEntity<Void> remove(@PathVariable Long id) {
        service.revokeMine(id);
        return ResponseEntity.noContent().build();
    }

    /** One-time challenge the phone signs during check-in; send the result with POST /api/attendance/check-in. */
    @PostMapping("/check-in/options")
    @PreAuthorize("hasAuthority('SELF_ATTENDANCE_CHECKIN')")
    public PasskeyService.Ceremony startCheckIn() {
        return service.startCheckIn();
    }

    @GetMapping("/employee/{employeeId}")
    @PreAuthorize("@authorizationService.hasOrganizationScope('EMPLOYEE_MANAGE')")
    public List<PasskeyService.DeviceView> employeeDevices(@PathVariable Long employeeId) {
        return service.devicesForEmployee(employeeId, TenantContext.getCurrentTenant());
    }

    /** HR removes a lost or replaced phone; the employee registers the new one. */
    @DeleteMapping("/employee/{employeeId}/{passkeyId}")
    @PreAuthorize("@authorizationService.hasOrganizationScope('EMPLOYEE_MANAGE')")
    public ResponseEntity<Void> removeEmployeeDevice(@PathVariable Long employeeId, @PathVariable Long passkeyId) {
        service.revokeForEmployee(employeeId, TenantContext.getCurrentTenant(), passkeyId);
        return ResponseEntity.noContent().build();
    }

    public record SignInPolicy(String policy) { }

    /** Company policy for fingerprint / face sign-in (same admins who manage the two-step verification policy). */
    @GetMapping("/policy")
    @PreAuthorize("hasRole('COMPANY_ADMIN') or hasRole('SUPER_ADMIN') or @authorizationService.hasOrganizationScope('USER_MANAGE')")
    public SignInPolicy signInPolicy() {
        return new SignInPolicy(service.signInPolicy(TenantContext.getCurrentTenant()));
    }

    @org.springframework.web.bind.annotation.PutMapping("/policy")
    @PreAuthorize("hasRole('COMPANY_ADMIN') or hasRole('SUPER_ADMIN') or @authorizationService.hasOrganizationScope('USER_MANAGE')")
    public SignInPolicy updateSignInPolicy(@RequestBody SignInPolicy request) {
        return new SignInPolicy(service.updateSignInPolicy(TenantContext.getCurrentTenant(), request == null ? null : request.policy()));
    }

    /** The caller's public IP, so HR can fill an office's network while sitting in that office. */
    @GetMapping("/network")
    @PreAuthorize("hasAuthority('ATTENDANCE_MANAGE') or hasAuthority('ORG_MANAGE')")
    public Map<String, String> currentNetwork(HttpServletRequest request) {
        return Map.of("ip", request.getRemoteAddr());
    }
}
