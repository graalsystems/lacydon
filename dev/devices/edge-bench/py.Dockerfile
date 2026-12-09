# Image Python du banc E0 (device ET plateforme) : dépendances seulement, le code arrive par ConfigMap
# (device) ou par montage en lecture seule (plateforme). Non-root.
FROM python:3.12-slim-bookworm@sha256:54c85f3c47607a77f32adec749d3c81d1348bf25833671f512b26a9b6d778cb3
RUN pip install --no-cache-dir paho-mqtt==2.1.0 PySocks==1.7.1 pika==1.4.4 cryptography==50.0.2
USER 65532:65532
