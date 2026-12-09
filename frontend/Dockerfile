FROM node:22-alpine AS build
RUN corepack enable && corepack prepare pnpm@11.8.0 --activate
WORKDIR /workspace
# Prefer npmmirror in China to avoid registry.npmjs.org timeouts during image builds.
RUN npm config set registry https://registry.npmmirror.com \
  && pnpm config set registry https://registry.npmmirror.com

ARG APP
ARG DIST_SUBPATH=
# Empty = same-origin /api via nginx proxy (docker). Local vite still defaults in source.
ARG VITE_API_BASE_URL=
ENV VITE_API_BASE_URL=$VITE_API_BASE_URL

COPY package.json pnpm-workspace.yaml pnpm-lock.yaml tsconfig.base.json ./
COPY apps/admin-web/package.json ./apps/admin-web/package.json
COPY apps/mall-web/package.json ./apps/mall-web/package.json
COPY apps/mobile-uniapp/package.json ./apps/mobile-uniapp/package.json
COPY apps/ops-screen/package.json ./apps/ops-screen/package.json
COPY packages ./packages
# Only the target app source — filtered frozen-lockfile install avoids unrelated app deps while matching CI lockfile.
COPY apps/${APP} ./apps/${APP}
RUN pnpm install --frozen-lockfile --filter "{.}" --filter "@geek-mall/${APP}..."
RUN pnpm --filter "@geek-mall/${APP}" build && cp -r apps/${APP}/dist${DIST_SUBPATH} /dist

FROM nginx:1.29-alpine
RUN apk upgrade --no-cache
COPY deploy/nginx-spa.conf /etc/nginx/conf.d/default.conf
COPY --from=build /dist /usr/share/nginx/html
HEALTHCHECK --interval=15s --timeout=3s --retries=5 CMD wget -qO- http://127.0.0.1/healthz || exit 1
