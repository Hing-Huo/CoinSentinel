FROM node:20-alpine
WORKDIR /app
COPY server.js package.json ./
ENV HOST=0.0.0.0 PORT=9000
EXPOSE 9000
USER node
CMD ["node", "server.js"]
