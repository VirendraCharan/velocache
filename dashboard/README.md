# VeloCache Dashboard

The React dashboard provides public demo views and a key-protected staff view backed by the Spring Boot API. Docker Compose serves its static build from Nginx on port 5173.

## Develop locally

Use Node 22. From this directory:

```sh
npm ci
npm run dev
```

Run `npm run lint` or `npm run build` to check the frontend. If the packaged dashboard already occupies port 5173, stop it before starting Vite.

The browser calls `VITE_API_BASE` directly, with `http://localhost:8080` as the default. Set `VITE_API_BASE` in the Vite environment before starting the dev server or building the static assets. A served static build uses the value baked in at build time. The application allows the dashboard origin `http://localhost:5173` by default. If you change the browser origin, update `velocache.cors.allowed-origin` for the API. See the [local development guide](../docs/local-development.md) for the stack and staff key setup. [API client](src/api.js) · [CORS configuration](../src/main/java/com/velocache/middleware/config/WebMvcConfig.java)
