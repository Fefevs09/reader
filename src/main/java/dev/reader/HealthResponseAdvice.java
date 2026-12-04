package dev.reader;

import java.util.Map;
import org.springframework.boot.health.actuate.endpoint.SystemHealthDescriptor;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

@ControllerAdvice
class HealthResponseAdvice implements ResponseBodyAdvice<Object> {
	@Override
	public boolean supports(MethodParameter type, Class<? extends HttpMessageConverter<?>> converter) { return true; }

	@Override
	public Object beforeBodyWrite(Object body, MethodParameter type, MediaType mediaType,
			Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
		if (body instanceof SystemHealthDescriptor health && request.getURI().getPath().equals("/actuator/health")) {
			return Map.of("status", health.getStatus().getCode());
		}
		return body;
	}
}
