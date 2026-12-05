FROM node:22-alpine
WORKDIR /app
COPY server.js .
ENV DATA_FILE=/data/data.json
RUN mkdir /data && chown node /data
VOLUME /data
USER node
EXPOSE 8787
CMD ["node", "server.js"]
