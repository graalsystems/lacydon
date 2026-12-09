// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

/** Échappement XML des fichiers de configuration Hadoop écrits par le NodeManager émulé. */
final class YarnXml {

    private YarnXml() {
    }

    static String esc(String v) {
        if (v == null) {
            return "";
        }
        return v.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }
}
