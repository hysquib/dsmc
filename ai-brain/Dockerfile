FROM node:22-alpine AS builder
WORKDIR /app
COPY package.json ./
RUN npm install --registry=https://registry.npmmirror.com
COPY tsconfig.json ./
COPY src ./src
RUN npm run build

FROM node:22-alpine
WORKDIR /app
ENV NODE_ENV=production
COPY package.json ./
RUN npm install --omit=dev --registry=https://registry.npmmirror.com
COPY --from=builder /app/dist ./dist
RUN mkdir -p /data/memory
CMD ["node", "--max-old-space-size=192", "dist/index.js"]
