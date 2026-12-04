package dev.reader;

import java.io.IOException;
import java.util.List;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
class ProductSecurityConfiguration {
	@Bean
	@Order(2)
	@Profile("!legacy")
	SecurityFilterChain product(HttpSecurity http, ProductSessions sessions) throws Exception {
		return http.securityMatcher("/api/**")
				.authorizeHttpRequests(auth -> auth.requestMatchers("/api/auth/login", "/api/auth/refresh", "/api/auth/register", "/api/auth/email-verification/resend", "/api/auth/email-verification/confirm", "/api/auth/password-reset/request", "/api/auth/password-reset/confirm", "/api/auth/google", "/api/auth/google/challenge", "/api/auth/google/email-confirmation").permitAll().anyRequest().authenticated())
				.csrf(csrf -> csrf.disable())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.exceptionHandling(errors -> errors.authenticationEntryPoint((req, res, ex) -> {
					res.setHeader("WWW-Authenticate", "Bearer"); ProblemResponses.write(res, 401);
				}).accessDeniedHandler((req, res, ex) -> ProblemResponses.write(res, 403)))
				.addFilterBefore(new BearerFilter(sessions), UsernamePasswordAuthenticationFilter.class).build();
	}

	@Bean
	@Order(3)
	SecurityFilterChain fallback(HttpSecurity http) throws Exception {
		return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll()).build();
	}

	private static final class BearerFilter extends OncePerRequestFilter {
		private final ProductSessions sessions;
		BearerFilter(ProductSessions sessions) { this.sessions = sessions; }
		@Override
		protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws ServletException, IOException {
			String header = request.getHeader("Authorization");
			if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
				ProductPrincipal principal;
				try { principal = sessions.authenticate(header.substring(7)); }
				catch (DataAccessResourceFailureException ex) { ProblemResponses.write(response, 503); return; }
				if (principal != null) SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(principal, null, List.of()));
			}
			chain.doFilter(request, response);
		}
	}
}
