# SPDX-License-Identifier: Apache-2.0
"""The procedures of the published list. A missing procedure raises Unsupported with its name."""

from ..errors import Unsupported

KNOWN_UNSUPPORTED = {
    "REG", "LOGISTIC", "GLM", "MIXED", "GENMOD", "SURVEYMEANS", "SURVEYFREQ", "SURVEYREG", "SURVEYLOGISTIC",
    "SURVEYSELECT", "UNIVARIATE", "CORR", "TTEST", "ANOVA", "NPAR1WAY", "PHREG", "LIFETEST", "ARIMA", "FORECAST",
    "SGSCATTER", "SGPANEL", "GPLOT", "GCHART", "GRAPH", "OPTIONS", "CASES", "S3",
    "SETINIT", "PRODUCT_STATUS", "HTTP", "JSON", "FCMP", "DS2", "IML", "LUA", "PYTHON", "OPTMODEL", "EXPAND",
    "TIMESERIES", "STANDARD", "RANK", "PRINTTO", "COPY", "CATALOG", "CIMPORT", "CPORT", "COMPARE", "DOCUMENT",
    "TEMPLATE", "STDIZE", "FASTCLUS", "CLUSTER", "PRINCOMP", "FACTOR", "DISCRIM", "HPSPLIT", "MI", "MIANALYZE",
}


def get_proc(name):
    from . import contents, datasets, format_, freq, impexp, means, print_, sort, sql, transpose
    table = {
        "SORT": sort.ProcSort, "PRINT": print_.ProcPrint, "MEANS": means.ProcMeans, "SUMMARY": means.ProcSummary,
        "FREQ": freq.ProcFreq, "SQL": sql.ProcSql, "TRANSPOSE": transpose.ProcTranspose,
        "CONTENTS": contents.ProcContents, "DATASETS": datasets.ProcDatasets, "APPEND": datasets.ProcAppend,
        "DELETE": datasets.ProcDelete, "FORMAT": format_.ProcFormat, "IMPORT": impexp.ProcImport,
        "EXPORT": impexp.ProcExport,
    }
    if name.upper() == "SGPLOT":
        from .sgplot import ProcSgplot
        return ProcSgplot
    if name.upper() == "REPORT":
        from .report import ProcReport
        return ProcReport
    if name.upper() == "TABULATE":
        from .tabulate import ProcTabulate
        return ProcTabulate
    cls = table.get(name.upper())
    if cls is None:
        raise Unsupported(f"PROC {name.upper()}")
    return cls
