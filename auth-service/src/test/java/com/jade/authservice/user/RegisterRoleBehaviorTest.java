package com.jade.authservice.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.jade.authservice.exception.ValidationException;
import com.jade.authservice.security.JwtService;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;

/**
 * Registration role rules: omitted/null role defaults to BUYER, BUYER and SELLER are accepted,
 * ADMIN is rejected (and nothing is saved). Invalid role values are rejected by the GraphQL enum
 * (see RegisterGraphQlTest). Synthetic data only.
 */
class RegisterRoleBehaviorTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static RegisterRequest request(Role role) {
        return new RegisterRequest("synthetic@example.test", "Syn-pass-12345", "Syn", "Thetic", role);
    }

    // ----- bean validation -----

    @Test
    void validationAcceptsOmittedRole() {
        assertTrue(validator.validate(request(null)).isEmpty(), "a missing role must not fail validation");
    }

    @Test
    void validationStillRejectsOtherInvalidFields() {
        var r = new RegisterRequest("not-an-email", "short", "", "", null);
        assertEquals(4, validator.validate(r).size());
    }

    // ----- service behaviour -----

    private final UserRepository repo = mock(UserRepository.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final JwtService jwt = mock(JwtService.class);
    private final UserService service = new UserService(repo, encoder, jwt);

    private User register(Role role) {
        when(repo.existsByEmail(any())).thenReturn(false);
        when(encoder.encode(any())).thenReturn("encoded");
        when(repo.save(any(User.class))).thenAnswer(i -> i.getArgument(0));
        when(jwt.generateToken(any(), any(), any())).thenReturn("synthetic-token");
        service.register(request(role));
        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(repo).save(saved.capture());
        return saved.getValue();
    }

    @Test
    void omittedRoleDefaultsToBuyer() {
        assertEquals(Set.of(Role.BUYER), register(null).getRoles());
    }

    @Test
    void explicitBuyerIsAccepted() {
        assertEquals(Set.of(Role.BUYER), register(Role.BUYER).getRoles());
    }

    @Test
    void explicitSellerKeepsExistingBehaviour() {
        assertEquals(Set.of(Role.SELLER), register(Role.SELLER).getRoles());
    }

    @Test
    void explicitAdminIsRejectedAndNothingIsSaved() {
        when(repo.existsByEmail(any())).thenReturn(false);
        assertThrows(ValidationException.class, () -> service.register(request(Role.ADMIN)));
        verify(repo, never()).save(any());
    }
}
