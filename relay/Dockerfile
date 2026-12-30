FROM python:3.12-alpine
COPY relay_ws.py /app/relay_ws.py
USER nobody
ENV PORT=8080 PYTHONUNBUFFERED=1
EXPOSE 8080
CMD ["python", "-I", "/app/relay_ws.py"]
