package dev.reader;

import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import io.swagger.v3.oas.annotations.security.SecuritySchemes;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import java.util.List;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("docs")
@OpenAPIDefinition(info = @Info(title = "Reader API", version = "1", description = "Métodos não suportados que chegam ao MVC retornam 405 com cabeçalho Allow e Problem Details. A proteção CSRF pode responder 403 antes do MVC para métodos de escrita sem token."))
@SecuritySchemes({@SecurityScheme(name = "basicAuth", type = SecuritySchemeType.HTTP, scheme = "basic"),
		@SecurityScheme(name = "bearerAuth", type = SecuritySchemeType.HTTP, scheme = "bearer")})
class OpenApiConfiguration {
	@Bean
	@Profile("legacy")
	OpenApiCustomizer legacyNotesSecurity() {
		return api -> api.getPaths().values().forEach(path -> path.readOperations().forEach(operation ->
				operation.setSecurity(List.of(new io.swagger.v3.oas.models.security.SecurityRequirement().addList("basicAuth")))));
	}
}
