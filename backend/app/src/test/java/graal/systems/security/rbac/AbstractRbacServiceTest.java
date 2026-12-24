package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class AbstractRbacServiceTest {

    @Test
    public void test() {

        assertThat(AbstractRbacService.checkPermissions("/project/read", Arrays.asList("/job/read", "/secret/write"))).isFalse();
        assertThat(AbstractRbacService.checkPermissions("/project/read", Arrays.asList("/project/read", "/project/write"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/project/write", Arrays.asList("/project/*"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/project/write", Arrays.asList("/*"))).isTrue();
    }

    /** An object whose name starts like another's ({@code identity-provider}, {@code identity}) is another object. */
    @Test
    public void aWildcardStopsAtTheSlash() {
        assertThat(AbstractRbacService.checkPermissions("/identity-provider/create", Arrays.asList("/identity/*"))).isFalse();
        assertThat(AbstractRbacService.checkPermissions("/identity-provider/edit", Arrays.asList("/identity/*"))).isFalse();
        assertThat(AbstractRbacService.checkPermissions("/identity/edit", Arrays.asList("/identity/*"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/identity/use", Arrays.asList("/identity/*"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/identity-provider/read", Arrays.asList("/identity-provider/*"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/identity-provider/read", Arrays.asList("/*"))).isTrue();
    }

    /** Every declared permission, against the wildcard of every declared object: only its own object matches. */
    @Test
    public void noObjectWildcardOpensAnotherObject() throws Exception {
        List<String> permissions = new ArrayList<>();
        for (Field field : CommonActions.class.getFields()) {
            String value = (String) field.get(null);
            if (value.startsWith("/") && value.indexOf('/', 1) > 0) {
                permissions.add(value);
            }
        }
        assertThat(permissions).hasSizeGreaterThan(100);
        for (String granted : permissions) {
            String object = granted.substring(0, granted.indexOf('/', 1) + 1);
            for (String asked : permissions) {
                assertThat(AbstractRbacService.checkPermissions(asked, List.of(object + "*")))
                        .as("%s* on %s", object, asked)
                        .isEqualTo(asked.startsWith(object));
            }
        }
    }

    /** A pattern that is not {@code …/*} is a plain string: it never matches by prefix. */
    @Test
    public void onlySlashStarIsAWildcard() {
        assertThat(AbstractRbacService.checkPermissions("/job/read", Arrays.asList("/job*"))).isFalse();
        assertThat(AbstractRbacService.checkPermissions("/job/read", Arrays.asList("*"))).isFalse();
    }
}
