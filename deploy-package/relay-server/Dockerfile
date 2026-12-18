FROM python:3.12-slim
WORKDIR /app
COPY relay_admin.py ./
RUN mkdir -p /data
EXPOSE 8081
VOLUME ["/data"]
CMD ["python", "relay_admin.py"]
