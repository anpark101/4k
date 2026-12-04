# 4K personal debrid — container image (for hosts that run Docker images)
FROM node:22-slim
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg ca-certificates python3 make g++ \
 && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY package.json package-lock.json ./
COPY stubs ./stubs
RUN npm ci --omit=dev --no-audit --no-fund && apt-get purge -y make g++ && apt-get autoremove -y
COPY . .
ENV HOST=0.0.0.0 PORT=8080 DATA_DIR=/data TORRENT_PORT=6881
VOLUME /data
EXPOSE 8080 6881/tcp 6881/udp 6882/udp
CMD ["node", "server.js"]
