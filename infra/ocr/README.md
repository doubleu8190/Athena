# Athena_OCR

独立无状态 OCR 识别微服务，基于 FastAPI + PaddleOCR（`PP-OCRv6_medium`）+ `pypdfium2`，对外提供统一 HTTP REST API，支持常见图片与扫描/混合型 PDF 按页识别。

## 核心端点

- `GET /healthz`：存活探针
- `GET /readyz`：就绪探针（模型预热完成返回 200，否则 503）
- `POST /v1/ocr/recognize`：`multipart/form-data` 上传图片或 PDF
- `POST /v1/ocr/recognize/base64`：`application/json` 传 Base64 文件内容

## 本地运行与测试

```bash
pip install -e ".[dev]"
pytest -m "not real_ocr"
uvicorn athena_ocr.main:app --host 0.0.0.0 --port 8095
```

## Docker 部署

```bash
# 默认 CPU 模式（模型缓存挂载到卷）
docker compose up -d --build

# 离线打包模型权重构建
docker build --build-arg PRELOAD_MODELS=true -t athena-ocr:latest .
```
