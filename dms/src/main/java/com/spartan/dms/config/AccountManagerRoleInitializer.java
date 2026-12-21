package com.spartan.dms.config;

import com.spartan.dms.entity.Role;
import com.spartan.dms.repository.RoleRepository;
import com.spartan.dms.security.SecurityUtils;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/** Live la um ACCOUNT_MANAGER role row irukkanum (DataInitializer local / dev la mattum odum). Login edhuvum create aagaadhu. */
@Component
@RequiredArgsConstructor
public class AccountManagerRoleInitializer implements CommandLineRunner {

    private final RoleRepository roles;

    @Override
    public void run(String... args) {
        if (roles.findByRoleName(SecurityUtils.ROLE_ACCOUNT_MANAGER).isEmpty())
            roles.save(Role.builder().roleName(SecurityUtils.ROLE_ACCOUNT_MANAGER)
                    .description("Calls DPs, records and closes their issues (view only for orders and stock)").active(true).build());
    }
}
