package dev.reader;

import java.nio.charset.StandardCharsets;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.AuthenticationEntryPoint;

@Configuration
class LocalSecurityConfiguration {

	@Bean
	PasswordEncoder passwordEncoder() {
		return new BCryptPasswordEncoder();
	}

	@Bean
	UserDetailsService localAccount(@Value("${reader.auth.username:}") String username,
			@Value("${reader.auth.password:}") String password, PasswordEncoder encoder) {
		if (username.isBlank() || password.isBlank()) {
			return ignored -> { throw new UsernameNotFoundException("Account unavailable"); };
		}
		if (username.length() > 255 || username.contains(":") || username.indexOf('\0') >= 0
				|| password.getBytes(StandardCharsets.UTF_8).length > 72) {
			throw new IllegalArgumentException("Invalid local account configuration");
		}
		var account = User.withUsername(username).password(encoder.encode(password))
				.roles("USER").build();
		return requested -> {
			if (!account.getUsername().equals(requested)) {
				throw new UsernameNotFoundException("Account unavailable");
			}
			return User.withUserDetails(account).build();
		};
	}

	@Bean
	@Order(1)
	@Profile("docs")
	SecurityFilterChain docs(HttpSecurity http) throws Exception {
		AuthenticationEntryPoint entryPoint = (request, response, exception) -> {
			response.setHeader("WWW-Authenticate", "Basic realm=\"Reader\"");
			ProblemResponses.write(response, 401);
		};
		return http.securityMatcher("/v3/api-docs", "/v3/api-docs.yaml", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**")
				.authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
				.httpBasic(basic -> basic.authenticationEntryPoint(entryPoint))
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)).build();
	}

	@Bean
	@Order(2)
	@Profile("legacy")
	SecurityFilterChain security(HttpSecurity http) throws Exception {
		AuthenticationEntryPoint entryPoint = (request, response, exception) -> {
			response.setHeader("WWW-Authenticate", "Basic realm=\"Reader\"");
			ProblemResponses.write(response, 401);
		};
		return http.securityMatcher("/api/notes", "/api/notes/**").authorizeHttpRequests(auth -> auth.anyRequest().authenticated())
				.httpBasic(basic -> basic.authenticationEntryPoint(entryPoint))
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.csrf(csrf -> csrf.ignoringRequestMatchers(request ->
						"POST".equals(request.getMethod()) && "/api/notes".equals(request.getServletPath())))
				.exceptionHandling(errors -> errors
						.authenticationEntryPoint(entryPoint)
						.accessDeniedHandler((request, response, exception) -> ProblemResponses.write(response, 403)))
				.build();
	}
}
