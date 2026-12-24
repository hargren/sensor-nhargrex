# Cloud Run image for the sensors admin page (server.py --cloud). No keys go into the image:
# on Cloud Run it runs as its own service account (see README.md).
FROM python:3.13-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt
COPY server.py index.html ./
RUN useradd --create-home app
USER app
CMD ["python", "server.py", "--cloud"]
