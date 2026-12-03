package org.earnlumens.mediastore.domain.user.repository;

import org.earnlumens.mediastore.domain.user.model.User;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface UserRepository {

    List<User> findAllById(List<String> ids);

    Optional<User> findByUsername(String username);

    Boolean existsByUsername(String username);

    Optional<User> findByOauthUserId(String oauthUserId);

    Boolean existsByOauthUserId(String oauthUserId);

    User save(User user);

    /**
     * Atomically redeems a login tempUUID issued at or after {@code issuedNotBefore}: clears
     * {@code tempUUID}/{@code tempUUIDCreatedAt} and returns the pre-update user. Concurrent
     * callers with the same UUID get at most one non-empty result.
     */
    Optional<User> consumeTempUUID(String tempUUID, Instant issuedNotBefore);
}
