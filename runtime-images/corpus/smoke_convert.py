# SPDX-License-Identifier: Apache-2.0
# Étape « conversion réelle » de smoke.sh et de smoke-local.sh (lu sur l'entrée standard).
import io
from markitdown import StreamInfo
from markitdown.converters import HtmlConverter

html = b"<html><body><h1>Titre</h1><p>Un paragraphe de test.</p></body></html>"
res = HtmlConverter().convert(
    io.BytesIO(html), StreamInfo(extension=".html", mimetype="text/html")
)
assert "# Titre" in res.markdown, res.markdown
print("convert ok")
