import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

const MARKDOWN_PACKAGES = new Set(["react-markdown", "remark-gfm"]);
const MARKDOWN_PACKAGE_PREFIXES = [
  "character-entities",
  "decode-named-character-reference",
  "hast-",
  "mdast-",
  "micromark",
  "property-information",
  "remark-",
  "space-separated-tokens",
  "unified",
  "unist-",
  "vfile",
];

function packageNameFromModuleId(moduleId: string): string | null {
  const marker = "/node_modules/";
  const markerIndex = moduleId.lastIndexOf(marker);
  if (markerIndex === -1) {
    return null;
  }
  const packagePath = moduleId.slice(markerIndex + marker.length);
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
  if (
    packageName === "react" ||
    packageName === "react-dom" ||
    packageName === "scheduler" ||
    packageName === "react-router" ||
    packageName === "react-router-dom" ||
    packageName === "use-sync-external-store"
  ) {
    return "react-vendor";
  }
  if (packageName.startsWith("@radix-ui/")) {
    return "radix-ui";
  }
  if (packageName.startsWith("@tanstack/")) {
    return "query";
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
