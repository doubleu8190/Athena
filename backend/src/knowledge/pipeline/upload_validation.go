package pipeline

import (
	"archive/zip"
	"bytes"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net/http"
	"path/filepath"
	"strings"
	"unicode/utf8"

	"athena-golang/src/web"

	"github.com/ledongthuc/pdf"
)

const maxOriginalBytes = 20 * 1024 * 1024
const maxPDFPages = 500
const maxExtractedChars = 10_000_000

// ValidateUpload validates the source before storage and returns its canonical media type.
func ValidateUpload(filename string, data []byte) (string, error) {
	if len(data) == 0 || len(data) > maxOriginalBytes {
		return "", web.NewDomainError(http.StatusRequestEntityTooLarge, "knowledge_file_size_invalid")
	}
	switch ext := strings.ToLower(filepath.Ext(filename)); ext {
	case ".txt", ".md", ".csv", ".json":
		if !utf8.Valid(data) {
			return "", web.ErrUnprocessable("knowledge_text_encoding_invalid")
		}
		if utf8.RuneCount(data) > maxExtractedChars {
			return "", web.NewDomainError(http.StatusRequestEntityTooLarge, "knowledge_extracted_text_limit")
		}
		return map[string]string{".txt": "text/plain", ".md": "text/markdown", ".csv": "text/csv", ".json": "application/json"}[ext], nil
	case ".pdf":
		if !bytes.HasPrefix(data, []byte("%PDF-")) {
			return "", web.ErrUnprocessable("knowledge_file_signature_invalid")
		}
		reader, err := pdf.NewReader(bytes.NewReader(data), int64(len(data)))
		if err != nil {
			return "", web.ErrUnprocessable("knowledge_pdf_invalid")
		}
		if reader.NumPage() > maxPDFPages {
			return "", web.ErrUnprocessable("knowledge_pdf_page_limit")
		}
		return "application/pdf", nil
	case ".docx":
		return "application/vnd.openxmlformats-officedocument.wordprocessingml.document", validateOfficeArchive(data, "word/document.xml")
	case ".xlsx":
		return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", validateOfficeArchive(data, "xl/workbook.xml")
	case ".pptx":
		return "application/vnd.openxmlformats-officedocument.presentationml.presentation", validateOfficeArchive(data, "ppt/presentation.xml")
	case ".png", ".jpg", ".jpeg":
		if _, _, err := imageDimensions(ext, data); err != nil {
			return "", err
		}
		if ext == ".png" {
			return "image/png", nil
		}
		return "image/jpeg", nil
	case ".doc", ".xls", ".ppt":
		return "", web.NewDomainError(http.StatusUnsupportedMediaType, "knowledge_legacy_office_unsupported")
	default:
		return "", web.NewDomainError(http.StatusUnsupportedMediaType, "knowledge_file_type_unsupported")
	}
}

func imageDimensions(ext string, data []byte) (image.Config, string, error) {
	if !isImageMagic(ext, data) {
		return image.Config{}, "", web.ErrUnprocessable("knowledge_file_signature_invalid")
	}
	info, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil {
		return image.Config{}, "", web.ErrUnprocessable("knowledge_image_invalid")
	}
	if info.Width <= 0 || info.Height <= 0 || int64(info.Width) > 40_000_000/int64(info.Height) {
		return image.Config{}, "", web.ErrUnprocessable("knowledge_image_too_large")
	}
	return info, format, nil
}

func validateOfficeArchive(data []byte, required string) error {
	const expandedLimit = 100 * 1024 * 1024
	zr, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil {
		return web.ErrUnprocessable("knowledge_office_archive_invalid")
	}
	if len(zr.File) > 4096 {
		return web.ErrUnprocessable("knowledge_archive_member_limit")
	}
	var expanded int64
	found := false
	for _, member := range zr.File {
		name := strings.ToLower(member.Name)
		if strings.HasPrefix(name, "/") || strings.Contains(name, "..") || strings.Contains(name, `\`) {
			return web.ErrUnprocessable("knowledge_office_archive_invalid")
		}
		if name == "encryptedpackage" || name == "encryptioninfo" {
			return web.ErrUnprocessable("knowledge_archive_encrypted")
		}
		if strings.HasSuffix(name, "vbaproject.bin") {
			return web.ErrUnprocessable("knowledge_office_macro_unsupported")
		}
		if member.FileInfo().IsDir() {
			continue
		}
		rc, err := member.Open()
		if err != nil {
			return web.ErrUnprocessable("knowledge_office_archive_invalid")
		}
		length, err := io.Copy(io.Discard, io.LimitReader(rc, expandedLimit-expanded+1))
		_ = rc.Close()
		expanded += length
		if expanded > expandedLimit {
			return web.NewDomainError(http.StatusRequestEntityTooLarge, "knowledge_archive_expanded_size_limit")
		}
		if err != nil {
			return web.ErrUnprocessable("knowledge_office_archive_invalid")
		}
		found = found || name == required
	}
	if !found {
		return web.ErrUnprocessable("knowledge_file_signature_invalid")
	}
	return nil
}
