import {
  apiGet,
  apiPatch,
  apiPost,
} from "../../shared/api/client";
import type {
  AuthProvidersResponse,
  LoginInput,
  MockUsersResponse,
  User,
} from "./model";

export function getAuthProviders(): Promise<AuthProvidersResponse> {
  return apiGet("/api/v1/auth/providers", {
    cache: "no-store",
  });
}

export function listMockUsers(): Promise<MockUsersResponse> {
  return apiGet("/api/v1/auth/mock/users", {
    cache: "no-store",
  });
}

export function listTestAccounts(): Promise<MockUsersResponse> {
  return apiGet("/api/v1/auth/test/accounts", {
    cache: "no-store",
  });
}

export function mockLogin(userId: string): Promise<User> {
  return apiPost("/api/v1/auth/mock/login", {
    body: { user_id: userId },
  });
}

export function testLogin(userId: string): Promise<User> {
  return apiPost("/api/v1/auth/test/login", {
    body: { user_id: userId },
  });
}

export function getCurrentUser(): Promise<User> {
  return apiGet("/api/v1/auth/me", {
    cache: "no-store",
  });
}

export function login(input: LoginInput): Promise<User> {
  return apiPost("/api/v1/auth/login", {
    body: input,
  });
}

export function logout(): Promise<void> {
  return apiPost("/api/v1/auth/logout");
}

export function updateCurrentUser(displayName: string): Promise<User> {
  return apiPatch("/api/v1/auth/me", {
    body: { display_name: displayName },
  });
}

export function changePassword(input: {
  current_password: string;
  new_password: string;
}): Promise<void> {
  return apiPost("/api/v1/auth/password", {
    body: input,
  });
}
