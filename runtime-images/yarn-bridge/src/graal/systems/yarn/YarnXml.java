// SPDX-License-Identifier: Apache-2.0
package graal.systems.yarn;

/** XML escaping of the Hadoop configuration files written by the emulated NodeManager. */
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
