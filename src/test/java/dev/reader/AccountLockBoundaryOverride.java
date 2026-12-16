package dev.reader;

import java.util.UUID;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

final class FlippingAccountLockBoundary implements AccountLockBoundary {
	private UUID flipOwner;

	void arm(UUID owner) { flipOwner = owner; }

	void clear() { flipOwner = null; }

	@Override
	public void afterLock(JdbcTemplate jdbc, UUID owner) {
		if (owner.equals(flipOwner)) jdbc.update("UPDATE reader_users SET no_stress_mode=FALSE WHERE id=?", owner);
	}
}

final class AccountLockBoundaryOverride {
	private AccountLockBoundaryOverride() {}

	static void install(ConfigurableApplicationContext context) {
		context.addBeanFactoryPostProcessor(factory -> {
			var registry = (BeanDefinitionRegistry) factory;
			if (registry.containsBeanDefinition("noOpAccountLockBoundary")) registry.removeBeanDefinition("noOpAccountLockBoundary");
			registry.registerBeanDefinition("noOpAccountLockBoundary", BeanDefinitionBuilder.genericBeanDefinition(FlippingAccountLockBoundary.class).getBeanDefinition());
		});
	}
}
