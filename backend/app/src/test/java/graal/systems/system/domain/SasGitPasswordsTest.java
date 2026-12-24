package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import graal.systems.system.GitLibrary;
import graal.systems.system.Job;
import graal.systems.system.PythonOptions;
import graal.systems.system.SASOptions;
import graal.systems.system.SasPrograms;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The git password of a sas job is sealed on write: the database and any read of the job only carry enc:v1:…. */
class SasGitPasswordsTest {

    private static final String SALT = "0123456789abcdef0123456789abcdef";
    private final EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore(SALT);

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        tenant.setMetadata(new Metadata());
        return tenant;
    }

    private static Job job(String password) {
        SASOptions o = new SASOptions();
        o.setProgram("main.sas");
        GitLibrary repository = new GitLibrary();
        repository.setUrl("https://git.example/team/sas.git");
        repository.setPassword(password);
        o.setRepository(repository);
        Job job = new Job();
        job.setId("job-1");
        job.setOptions(o);
        return job;
    }

    private static String password(Job job) {
        return ((SASOptions) job.getOptions()).getRepository().getPassword();
    }

    @Test
    @DisplayName("a plaintext password is sealed for THIS job; reread and sent back as is (PATCH), it stays the same")
    void sealsOnceAndKeepsASealedValue() {
        Job job = job("token-dummy");
        SasGitPasswords.seal(this.store, tenant(), "job-1", job);
        String sealed = password(job);
        assertThat(sealed).startsWith("enc:").doesNotContain("token-dummy");
        assertThat(this.store.open(tenant(), SasPrograms.gitPasswordKey("job-1"), sealed)).isEqualTo("token-dummy");

        SasGitPasswords.seal(this.store, tenant(), "job-1", job);
        assertThat(password(job)).isEqualTo(sealed);
    }

    @Test
    @DisplayName("a value sealed for ANOTHER job is refused (explicit 400); without a password, without a store or outside sas: nothing")
    void refusesAValueSealedForAnotherJob() {
        String other = this.store.seal(tenant(), SasPrograms.gitPasswordKey("job-2"), "token-dummy");
        assertThatThrownBy(() -> SasGitPasswords.seal(this.store, tenant(), "job-1", job(other)))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.password");

        Job none = job(null);
        SasGitPasswords.seal(this.store, tenant(), "job-1", none);
        assertThat(password(none)).isNull();
        Job noStore = job("token-dummy");
        SasGitPasswords.seal(null, tenant(), "job-1", noStore);
        assertThat(password(noStore)).isEqualTo("token-dummy");
        Job python = new Job();
        python.setOptions(new PythonOptions());
        SasGitPasswords.seal(this.store, tenant(), "job-1", python);
    }
}
