package com.haodaone.attendance.passkey;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EmployeePasskeyRepository extends JpaRepository<EmployeePasskey, Long> {
    List<EmployeePasskey> findAllByUserIdAndRevokedAtIsNullOrderByCreatedAtDesc(Long userId);

    List<EmployeePasskey> findAllByUserIdOrderByCreatedAtDesc(Long userId);

    Optional<EmployeePasskey> findByCredentialId(String credentialId);

    List<EmployeePasskey> findAllByCredentialIdAndRevokedAtIsNull(String credentialId);

    Optional<EmployeePasskey> findFirstByUserIdOrderByCreatedAtAsc(Long userId);

    List<EmployeePasskey> findAllByUserHandle(String userHandle);
}
