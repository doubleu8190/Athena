package model

import (
	"io"
	"time"

	"athena-golang/src/file/entity"
)

type SessionFileResponse struct {
	ID                  string    `json:"id"`
	SessionID           string    `json:"session_id"`
	Source              string    `json:"source"`
	Filename            string    `json:"filename"`
	Label               *string   `json:"label"`
	MimeType            string    `json:"mime_type"`
	SizeBytes           int64     `json:"size_bytes"`
	SHA256              string    `json:"sha256"`
	SourceCallID        *string   `json:"source_call_id"`
	OutputIndex         *int      `json:"output_index"`
	ExtractionStatus    string    `json:"extraction_status"`
	ExtractedTextBytes  *int64    `json:"extracted_text_bytes"`
	ExtractionErrorCode *string   `json:"extraction_error_code"`
	CreatedAt           time.Time `json:"created_at"`
}

func SessionFileResponseFromEntity(e *entity.SessionFileEntity) SessionFileResponse {
	return SessionFileResponse{
		ID:                  e.ID,
		SessionID:           e.SessionID,
		Source:              e.Source,
		Filename:            e.Filename,
		Label:               e.Label,
		MimeType:            e.MimeType,
		SizeBytes:           e.SizeBytes,
		SHA256:              e.SHA256,
		SourceCallID:        e.SourceCallID,
		OutputIndex:         e.OutputIndex,
		ExtractionStatus:    e.ExtractionStatus,
		ExtractedTextBytes:  e.ExtractedTextBytes,
		ExtractionErrorCode: e.ExtractionErrorCode,
		CreatedAt:           e.CreatedAt,
	}
}

type SessionFileListResponse struct {
	Items           []SessionFileResponse `json:"items"`
	NextAfterFileID *string               `json:"next_after_file_id"`
}

type SessionFileContentResponse struct {
	File       SessionFileResponse `json:"file"`
	SourceKind string              `json:"source_kind"`
	Offset     int64               `json:"offset"`
	NextOffset int64               `json:"next_offset"`
	Content    string              `json:"content"`
	EOF        bool                `json:"eof"`
	HasMore    bool                `json:"has_more"`
}

type DownloadedFileStream struct {
	File   SessionFileResponse
	Stream io.ReadCloser
}
