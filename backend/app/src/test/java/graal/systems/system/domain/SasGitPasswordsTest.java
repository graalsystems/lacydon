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

/** Le mot de passe git d'un job sas est scellé à l'écriture : la base et toute lecture du job ne portent que enc:v1:…. */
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
        repository.setUrl("https://git.example/equipe/sas.git");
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
    @DisplayName("un mot de passe en clair est scellé pour CE job ; relu et renvoyé tel quel (PATCH), il reste le même")
    void sealsOnceAndKeepsASealedValue() {
        Job job = job("jeton-factice");
        SasGitPasswords.seal(this.store, tenant(), "job-1", job);
        String sealed = password(job);
        assertThat(sealed).startsWith("enc:").doesNotContain("jeton-factice");
        assertThat(this.store.open(tenant(), SasPrograms.gitPasswordKey("job-1"), sealed)).isEqualTo("jeton-factice");

        SasGitPasswords.seal(this.store, tenant(), "job-1", job);
        assertThat(password(job)).isEqualTo(sealed);
    }

    @Test
    @DisplayName("une valeur scellée pour un AUTRE job est refusée (400 nommé) ; sans mot de passe, sans magasin ou hors sas : rien")
    void refusesAValueSealedForAnotherJob() {
        String other = this.store.seal(tenant(), SasPrograms.gitPasswordKey("job-2"), "jeton-factice");
        assertThatThrownBy(() -> SasGitPasswords.seal(this.store, tenant(), "job-1", job(other)))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.password");

        Job none = job(null);
        SasGitPasswords.seal(this.store, tenant(), "job-1", none);
        assertThat(password(none)).isNull();
        Job noStore = job("jeton-factice");
        SasGitPasswords.seal(null, tenant(), "job-1", noStore);
        assertThat(password(noStore)).isEqualTo("jeton-factice");
        Job python = new Job();
        python.setOptions(new PythonOptions());
        SasGitPasswords.seal(this.store, tenant(), "job-1", python);
    }
}
