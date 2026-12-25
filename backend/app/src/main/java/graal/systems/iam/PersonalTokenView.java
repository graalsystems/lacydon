/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

package graal.systems.iam;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/**
 * What the API says of a personal token. Its owner sees the scopes and the last four characters; an administrator sees
 * names and dates only; the value ({@code token}) is in the answer to its creation and nowhere else.
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record PersonalTokenView(String id, String name, List<String> scopes, @JsonProperty("last_four") String lastFour,
                                Instant created, Instant expires, Instant revoked,
                                @JsonProperty("last_used") Instant lastUsed, String token) {

    public static PersonalTokenView forOwner(PersonalToken t) {
        return new PersonalTokenView(t.id(), t.name(), t.scopes().stream().sorted().toList(), t.lastFour(), t.created(),
                t.expires(), t.revoked(), t.lastUsed(), null);
    }

    public static PersonalTokenView forAdministrator(PersonalToken t) {
        return new PersonalTokenView(t.id(), t.name(), null, null, t.created(), t.expires(), t.revoked(), t.lastUsed(), null);
    }

    public PersonalTokenView withToken(String value) {
        return new PersonalTokenView(this.id, this.name, this.scopes, this.lastFour, this.created, this.expires,
                this.revoked, this.lastUsed, value);
    }

    @Override
    public String toString() {
        return "PersonalTokenView[" + this.id + "]";
    }
}
