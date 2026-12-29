package com.waypoint.repository;

import com.waypoint.entity.User;
import com.waypoint.enums.AccountStatus;
import com.waypoint.enums.LoginEmailResult;
import com.waypoint.enums.UserRole;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface UserRepository extends MongoRepository<User, String> {

    @Query("{ '_id': ?0, 'organizationId': ?1, 'role': 'EMPLOYEE', 'accountStatus': 'ACTIVE' }")
    @Update("{ '$set': { 'role': 'HR', 'updatedAt': ?2 } }")
    long promoteActiveEmployeeToHr(String userId, String organizationId, LocalDateTime updatedAt);

    @Query("{ '_id': ?0, 'organizationId': ?1, 'role': 'COMPANY_ADMIN', 'accountStatus': 'ACTIVE', 'loginId': ?2 }")
    @Update("{ '$set': { 'loginId': ?3, 'updatedAt': ?4 } }")
    long updateAdminLoginId(String userId, String organizationId, String previous, String loginId, LocalDateTime updatedAt);

    @Query("{ '_id': ?0, 'organizationId': ?1, 'role': ?2, 'accountStatus': 'ACTIVE', "
            + "'mustChangePassword': true, 'email': ?3, 'passwordHash': ?4 }")
    @Update("{ '$set': { 'email': ?5, 'passwordHash': ?6, 'welcomeVersion': ?7, 'updatedAt': ?8, "
            + "'loginEmailResult': 'UNCONFIRMED', 'loginEmailAt': ?8, 'loginEmailRecipient': ?5 }, "
            + "'$unset': { 'loginEmailFailure': '' } }")
    long replaceWelcomeCredentials(String id, String organizationId, UserRole role, String previousEmail,
            String previousHash, String email, String hash, String version, LocalDateTime now);

    /** Matches the password the email carried, so a slower earlier send cannot overwrite the result of a newer one. */
    @Query("{ '_id': ?0, 'passwordHash': ?1 }")
    @Update("{ '$set': { 'loginEmailResult': ?2, 'loginEmailFailure': ?3 } }")
    long recordLoginEmail(String id, String passwordHash, LoginEmailResult result, String failure);

    @Query("{ '_id': ?0, 'passwordHash': ?1, 'mustChangePassword': true, 'accountStatus': 'ACTIVE' }")
    @Update("{ '$set': { 'passwordHash': ?2, 'mustChangePassword': ?3, 'updatedAt': ?4 } }")
    long changePendingPassword(String id, String oldHash, String newHash, boolean stillPending, LocalDateTime now);

    boolean existsByEmail(String email);

    boolean existsByLoginId(String loginId);

    Optional<User> findByEmail(String email);

    Optional<User> findByLoginId(String loginId);

    List<User> findByRole(UserRole role);

    List<User> findByOrganizationIdAndRoleIn(String organizationId, Collection<UserRole> roles);

    List<User> findByOrganizationIdAndAccountStatusAndRoleIn(
            String organizationId, AccountStatus accountStatus, Collection<UserRole> roles);

    List<User> findByAccountStatusAndRoleIn(AccountStatus accountStatus, Collection<UserRole> roles);

    List<User> findByIdIn(Collection<String> ids);

    List<User> findByOrganizationIdAndRoleAndAccountStatus(
            String organizationId, UserRole role, AccountStatus accountStatus);
}
