package com.orchestrix.identity.domain;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserRepository extends JpaRepository<User, Long> {

    /** Exact comparison: pass {@link EmailAddress#canonical}. */
    Optional<User> findByEmail(String canonicalEmail);

    /** Only an extra guard for registration. To find an account, use {@link #findByEmail}. */
    boolean existsByEmailIgnoreCase(String email);
}
