// SPDX-License-Identifier: Apache-2.0
package graal.systems.core;

import lombok.Data;

@Data
public class Bank {
    private String bic;
    private String name;
    private String iban;
}
