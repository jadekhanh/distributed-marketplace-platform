package com.jade.authservice.user;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.graphql.GraphQlTest;
import org.springframework.graphql.test.tester.GraphQlTester;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Real auth schema + real UserMutation, UserService as a test double. Synthetic data only. */
@GraphQlTest(UserMutation.class)
class RegisterGraphQlTest {

    @Autowired GraphQlTester graphQl;
    @MockitoBean UserService userService;

    private static final String SELECTION = "{ token userId email roles }";

    private String register(String roleArg) {
        return "mutation { register(request: {email: \"synthetic@example.test\", password: \"Syn-pass-12345\", "
                + "firstName: \"Syn\", lastName: \"Thetic\"" + roleArg + "}) " + SELECTION + " }";
    }

    private RegisterRequest captured() {
        ArgumentCaptor<RegisterRequest> c = ArgumentCaptor.forClass(RegisterRequest.class);
        verify(userService).register(c.capture());
        return c.getValue();
    }

    private void stubOk() {
        when(userService.register(any())).thenReturn(
                new LoginResponse("synthetic-token", 1L, "synthetic@example.test", "Syn", "Thetic", Set.of(Role.BUYER)));
    }

    @Test
    void omittedRoleIsAcceptedByTheGraphQlContract() {
        stubOk();
        graphQl.document(register("")).execute().errors().verify()
                .path("register.email").entity(String.class).isEqualTo("synthetic@example.test");
        org.junit.jupiter.api.Assertions.assertNull(captured().role());
    }

    @Test
    void explicitNullRoleBehavesLikeOmitted() {
        stubOk();
        graphQl.document(register(", role: null")).execute().errors().verify();
        org.junit.jupiter.api.Assertions.assertNull(captured().role());
    }

    @Test
    void explicitBuyerIsPassedThrough() {
        stubOk();
        graphQl.document(register(", role: BUYER")).execute().errors().verify();
        org.junit.jupiter.api.Assertions.assertEquals(Role.BUYER, captured().role());
    }

    @Test
    void unknownRoleValueIsRejectedBeforeReachingTheService() {
        graphQl.document(register(", role: SUPERUSER")).execute().errors()
                .satisfy(errors -> org.junit.jupiter.api.Assertions.assertFalse(errors.isEmpty(), "invalid role must produce a GraphQL error"));
        verify(userService, never()).register(any());
    }
}
