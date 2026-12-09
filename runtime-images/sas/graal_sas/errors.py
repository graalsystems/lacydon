# SPDX-License-Identifier: Apache-2.0
"""Les trois façons dont un programme s'arrête, et leur code de sortie.

| Code | Sens |
|---|---|
| 0 | aucune ERROR (des WARNING sont possibles) |
| 1 | panne du moteur : une exception Python qui n'a pas été traduite en ERROR |
| 2 | au moins une ERROR du programme |
| 3 | une construction que graal-sas ne prend pas en charge (liste publiée) |

Le principe n° 1 du moteur (docs/adr/0052) : **jamais de faux vert**. Une construction reconnue mais
non prise en charge lève ``Unsupported`` avec son nom ; elle n'est jamais ignorée en silence.
"""

EXIT_OK = 0
EXIT_CRASH = 1
EXIT_ERROR = 2
EXIT_UNSUPPORTED = 3


class SasError(Exception):
    """Une ERROR du programme (code 2) : syntaxe, variable inconnue, table absente…"""

    exit_code = EXIT_ERROR

    def __init__(self, message, line=None):
        super().__init__(message)
        self.message = message
        self.line = line


class Unsupported(SasError):
    """Une construction hors de la liste publiée (code 3)."""

    exit_code = EXIT_UNSUPPORTED

    def __init__(self, construct, line=None, detail=None):
        msg = f"{construct} n'est pas prise en charge par graal-sas (voir la liste publiée)"
        if detail:
            msg += f" : {detail}"
        super().__init__(msg, line)
        self.construct = construct


class StopStep(Exception):
    """Fin normale d'une étape DATA (fin de fichier sur SET/INPUT, STOP)."""


class AbortProgram(Exception):
    """ABORT, ENDSAS, %ABORT : tout s'arrête."""

    def __init__(self, code=EXIT_ERROR):
        super().__init__(code)
        self.code = code
