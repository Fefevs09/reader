package dev.reader;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.ConfigurableApplicationContext;

final class AccountLockBoundaryOverride {
	static final AtomicReference<UUID> flipOwner = new AtomicReference<>();

	private AccountLockBoundaryOverride() {}

	static void install(ConfigurableApplicationContext context) {
		context.addBeanFactoryPostProcessor(factory -> {
			var registry = (BeanDefinitionRegistry) factory;
			if (registry.containsBeanDefinition("noOpAccountLockBoundary")) registry.removeBeanDefinition("noOpAccountLockBoundary");
			registry.registerBeanDefinition("noOpAccountLockBoundary", BeanDefinitionBuilder.genericBeanDefinition(AccountLockBoundary.class,
					() -> (AccountLockBoundary) (jdbc, owner) -> {
						if (owner.equals(flipOwner.get())) jdbc.update("UPDATE reader_users SET no_stress_mode=FALSE WHERE id=?", owner);
					}).getBeanDefinition());
		});
	}
}
