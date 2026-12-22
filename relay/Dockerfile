FROM node:20-alpine
WORKDIR /app
COPY server.js package.json ./
RUN mkdir -p /app/data && chown node:node /app/data
ENV HOST=0.0.0.0 PORT=9000 ANNOUNCEMENTS_FILE=/app/data/announcements.json AUDIT_LOG=/app/data/audit.log
VOLUME ["/app/data"]
EXPOSE 9000
USER node
CMD ["node", "server.js"]
