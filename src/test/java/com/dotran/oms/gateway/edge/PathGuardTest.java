package com.dotran.oms.gateway.edge;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.dotran.oms.gateway.edge.PathGuard.Verdict;

class PathGuardTest {

	@ParameterizedTest
	@ValueSource(strings = {"/v1/store/merchants/1/stores/2", "/v1/inventory/inventories/products/p1",
			"/v1/order/merchants/1/stores/2/orders", "/v1/customer/me",
			"/v1/cart/me", "/v1/cart/me/lines/0b0f7c1e-1111-4222-8333-444455556666",
			"/v1/store/a%20b/c", "/v1/store/caf%C3%A9",
			"/v1/store/merchants/admin", "/v1/store/a.b/..c", "/v1/store/%41", "/auth/csrf", "/auth/sign-up", "/auth/login", "/auth/me",
			"/auth/password", "/auth/logout", "/auth/sign-out-everywhere"})
	void publicApiPasses(String path) {
		assertThat(PathGuard.check(path)).isEqualTo(Verdict.PASS);
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = {"", "*", "/", "/v1", "/v1/", "/v1/store", "/v1/store/", "/v1/store/merchants/", "/v1/store/merchants/1/stores/", "/v1/promotion/x", "/v2/store/x",
			"/V1/store/x", "/internal/v1/store/x", "/%69nternal/v1/x", "/actuator/health", "/auth", "/auth/", "/auth/login/", "/auth/signup", "/auth/Password", "/auth/login/x",
			"/v1/store/admin/merchants", "/v1/store/admin", "/v1/inventory/admin/x", "/v1/order/Admin/x", "/v1/customer", "/v1/customer/", "/v1/customer/me/",
			"/v1/customer/admin/x", "/v1/customers/me",
			"/v1/cart", "/v1/cart/", "/v1/cart/me/", "/v1/cart/admin/x", "/v1/carts/me",
			"/v1/store/%61dmin/merchants", "/login"})
	void everythingElseIsUnknown(String path) {
		assertThat(PathGuard.check(path)).isEqualTo(Verdict.UNKNOWN);
	}

	@ParameterizedTest
	@ValueSource(strings = {"//v1/store/x", "/v1//store/x", "/v1/store/x//", "/v1/store/./x", "/v1/store/x/..",
			"/v1/store/x/../admin/y", "/v1/store/%2e%2e/x", "/v1/store/%2E/x", "/v1/store/.%2e/x", "/v1/store/a%2fb",
			"/v1/store/a%2Fb", "/v1/store/a%5cb", "/v1/store/a\\b", "/v1/store/a%252fb", "/v1/store/a%00",
			"/v1/store/a%0d%0ab", "/v1/store/a%7f", "/v1/store/x;a=b", "/v1/store;/admin/x", "/v1/store/x%3Ba",
			"/v1/store/a%c0%afb", "/v1/store/a%ff", "/v1/store/a%zz", "/v1/store/a%4", "/v1/store/a%"})
	void ambiguousPathsAreMalformed(String path) {
		assertThat(PathGuard.check(path)).isEqualTo(Verdict.MALFORMED);
	}
}
