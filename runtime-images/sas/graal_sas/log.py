# SPDX-License-Identifier: Apache-2.0
"""Le journal : la FORME d'un journal SAS (NOTE:, WARNING:, ERROR:, numéros de ligne), en français,
sans aucun texte copié de SAS. Il part sur stdout (collecté comme tout journal de run)."""

import sys


class Log:
    def __init__(self, stream=None, echo_source=True):
        self.stream = stream if stream is not None else sys.stdout
        self.notes = 0
        self.warnings = 0
        self.errors = 0
        self.echo_source = echo_source
        self.lines = []  # copie en mémoire (tests, résultats)

    def _write(self, text):
        for line in str(text).split("\n"):
            self.lines.append(line)
            self.stream.write(line + "\n")
        self.stream.flush()

    def raw(self, text):
        self._write(text)

    def source(self, line_no, text):
        if not self.echo_source:
            return
        for i, line in enumerate(str(text).rstrip("\n").split("\n")):
            self._write(f"{line_no + i if line_no else '':>6}  {line}")

    def note(self, text):
        self.notes += 1
        self._write(f"NOTE: {text}")

    def warning(self, text):
        self.warnings += 1
        self._write(f"WARNING: {text}")

    def error(self, text, line=None):
        self.errors += 1
        where = f" (ligne {line})" if line else ""
        self._write(f"ERROR{where}: {text}")

    def text(self):
        return "\n".join(self.lines)
