# syntax=docker/dockerfile:1
# Imagen del servidor Y-Glasses (Linux). Ver README.md → "Ejecutar como servicio" → Docker.
#
#   docker build -t yglass-server .                                  # básica (mock, Gemini, Ollama)
#   docker build -t yglass-server:whisper --build-arg EXTRAS=whisper .
#   docker build --build-arg EXTRAS="whisper postgres" .             # varios extras
#
# EXTRAS son los extras de pyproject.toml (whisper, postgres), separados por espacios.
# Con whisper la imagen pesa bastante más (CTranslate2, ONNX Runtime y PyAV con FFmpeg): ver
# README. Los modelos de Whisper NO van en la imagen: se descargan la primera vez en
# HF_HOME (/cache/huggingface), que conviene montar como volumen.

ARG PYTHON_VERSION=3.13
ARG UV_VERSION=0.11.7

FROM ghcr.io/astral-sh/uv:${UV_VERSION} AS uv

# --- Etapa 1: entorno virtual con las dependencias del uv.lock ---------------------------
FROM python:${PYTHON_VERSION}-slim AS build
ARG EXTRAS=""
COPY --from=uv /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    UV_PYTHON_DOWNLOADS=never \
    UV_PYTHON=/usr/local/bin/python3 \
    UV_PROJECT_ENVIRONMENT=/app/.venv
WORKDIR /src

# Primero solo las dependencias (capa que se reutiliza mientras no cambie uv.lock).
# $extra_args va sin comillas a propósito: son varias palabras (--extra X --extra Y).
COPY pyproject.toml uv.lock ./
# hadolint ignore=SC2086
RUN --mount=type=cache,target=/root/.cache/uv \
    set -eu; extra_args=""; \
    for e in $EXTRAS; do extra_args="$extra_args --extra $e"; done; \
    uv sync --locked --no-dev --no-install-project $extra_args

# Después el paquete, instalado (no editable) dentro del venv.
COPY README.md ./
COPY yglass_server ./yglass_server
# hadolint ignore=SC2086
RUN --mount=type=cache,target=/root/.cache/uv \
    set -eu; extra_args=""; \
    for e in $EXTRAS; do extra_args="$extra_args --extra $e"; done; \
    uv sync --locked --no-dev --no-editable $extra_args

# --- Etapa 2: imagen final, sin uv ni código fuente ---------------------------------------
FROM python:${PYTHON_VERSION}-slim
ARG EXTRAS=""
ARG APP_UID=10001
LABEL org.opencontainers.image.title="yglass-server" \
      org.opencontainers.image.description="Servidor 'cerebro' de Y-Glasses (STT + VLM para Google Glass EE2)" \
      dev.yglasses.extras="${EXTRAS}"

RUN groupadd --system --gid "${APP_UID}" app \
 && useradd --system --uid "${APP_UID}" --gid app --home-dir /app --shell /usr/sbin/nologin app \
 && mkdir -p /app/data /app/scripts /cache/huggingface \
 && chown -R app:app /app /cache

COPY --from=build /app/.venv /app/.venv
COPY --chown=app:app scripts /app/scripts

# El paquete está instalado en site-packages: las rutas por defecto (data/ y scripts/ junto al
# código) no servirían, así que se fijan aquí. YGLASS_HOST=0.0.0.0 es dentro del contenedor;
# quién lo alcanza lo decide el puerto publicado (ver docker-compose.yml).
ENV PATH=/app/.venv/bin:$PATH \
    PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    YGLASS_HOST=0.0.0.0 \
    YGLASS_PORT=8000 \
    YGLASS_INVENTORY_DB=/app/data/inventory.db \
    YGLASS_SCRIPTS_DIR=/app/scripts \
    HF_HOME=/cache/huggingface

# UID numérico: así Kubernetes (runAsNonRoot) y los volúmenes lo ven sin resolver nombres.
USER ${APP_UID}:${APP_UID}
WORKDIR /app
VOLUME ["/app/data", "/cache/huggingface"]
EXPOSE 8000

# /health no pide token. Con TLS (YGLASS_SSL_CERTFILE) se pide por https sin verificar el
# certificado: es una comprobación local. start-period largo: con Whisper, la primera vez se
# descarga el modelo antes de aceptar conexiones.
HEALTHCHECK --interval=30s --timeout=5s --start-period=180s --retries=3 \
    CMD ["python", "-c", "import os, ssl, urllib.request as u; tls = bool(os.environ.get('YGLASS_SSL_CERTFILE')); u.urlopen(('https' if tls else 'http') + '://127.0.0.1:' + os.environ.get('YGLASS_PORT', '8000') + '/health', timeout=4, context=ssl._create_unverified_context() if tls else None)"]

# uvicorn gestiona SIGTERM (docker stop) y cierra ordenadamente.
CMD ["yglass-server"]
