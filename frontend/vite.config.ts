import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

const MARKDOWN_PACKAGES = new Set([
  "@ungap/structured-clone",
  "bail",
  "ccount",
  "character-entities",
  "character-entities-html4",
  "character-entities-legacy",
  "character-reference-invalid",
  "comma-separated-tokens",
  "debug",
  "decode-named-character-reference",
  "dequal",
  "devlop",
  "escape-string-regexp",
  "extend",
  "html-url-attributes",
  "inline-style-parser",
  "is-alphabetical",
  "is-alphanumerical",
  "is-decimal",
  "is-hexadecimal",
  "is-plain-obj",
  "longest-streak",
  "markdown-table",
  "ms",
  "parse-entities",
  "property-information",
  "react-markdown",
  "remark-gfm",
  "space-separated-tokens",
  "stringify-entities",
  "style-to-object",
  "trim-lines",
  "trough",
  "zwitch",
]);
const MARKDOWN_PACKAGE_PREFIXES = [
  "character-entities",
  "estree-util-",
  "hast-",
  "mdast-",
  "micromark",
  "remark-",
  "unified",
  "unist-",
  "vfile",
];
const RADIX_PACKAGES = new Set([
  "aria-hidden",
  "detect-node-es",
  "get-nonce",
  "react-remove-scroll",
  "react-remove-scroll-bar",
  "react-style-singleton",
  "tslib",
  "use-callback-ref",
  "use-sidecar",
]);
const RADIX_PACKAGE_PREFIXES = ["@floating-ui/", "@radix-ui/"];
const REACT_VENDOR_PACKAGES = new Set([
  "cookie",
  "js-tokens",
  "loose-envify",
  "react",
  "react-dom",
  "react-router",
  "react-router-dom",
  "scheduler",
  "set-cookie-parser",
  "use-sync-external-store",
]);

function packageNameFromModuleId(moduleId: string): string | null {
  const queryIndex = moduleId.indexOf("?");
  const withoutQuery = queryIndex >= 0 ? moduleId.slice(0, queryIndex) : moduleId;
  const normalized = withoutQuery.replace(/\\/g, "/");
  const marker = "node_modules/";
  let markerIndex = normalized.lastIndexOf(`/${marker}`);
  if (markerIndex >= 0) {
    markerIndex += 1;
  } else if (normalized.startsWith(marker)) {
    markerIndex = 0;
  } else {
    return null;
  }
  const packagePath = normalized.slice(markerIndex + marker.length);
  const segments = packagePath.split("/");
  if (segments[0]?.startsWith("@")) {
    return segments.length >= 2 ? `${segments[0]}/${segments[1]}` : null;
  }
  return segments[0] ?? null;
}

function vendorChunkName(moduleId: string): string | undefined {
  const packageName = packageNameFromModuleId(moduleId);
  if (!packageName) {
    return undefined;
  }
  if (REACT_VENDOR_PACKAGES.has(packageName)) {
    return "react-vendor";
  }
  if (
    RADIX_PACKAGES.has(packageName) ||
    RADIX_PACKAGE_PREFIXES.some((prefix) => packageName.startsWith(prefix))
  ) {
    return "radix-ui";
  }
  if (packageName.startsWith("@tanstack/")) {
    return "query";
  }
  if (packageName === "lucide-react") {
    return "icons";
  }
  if (
    MARKDOWN_PACKAGES.has(packageName) ||
    MARKDOWN_PACKAGE_PREFIXES.some((prefix) => packageName.startsWith(prefix))
  ) {
    return "markdown";
  }
  return "vendor";
}

export default defineConfig({
  // 引入 Tailwind CSS v4 Vite 插件，与 React 插件并行编译原子样式与主题变量。
  plugins: [tailwindcss(), react()],
  build: {
    rollupOptions: {
      output: {
        manualChunks: vendorChunkName,
      },
    },
  },
  server: {
    proxy: {
      "/api": {
        // 支持通过 VITE_API_PROXY_TARGET 对接 Python / Go / Java 等独立后端服务。
        target: process.env.VITE_API_PROXY_TARGET ?? "http://127.0.0.1:8000",
        // 保留浏览器 Host 与 Origin，让后端现有的同源/CSRF 校验继续生效。
        changeOrigin: false,
      },
    },
  },
  test: {
    environment: "jsdom",
    setupFiles: "./src/test/setup.ts",
    include: ["src/**/*.test.{ts,tsx}"],
    clearMocks: true,
    restoreMocks: true,
  },
});
