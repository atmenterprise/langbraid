// An MCP tool written in Go, for a LangBraid agent to call over stdio.
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"log"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type input struct {
	Text string `json:"text" jsonschema:"the text to hash"`
}

type output struct {
	SHA256 string `json:"sha256"`
}

func hash(_ context.Context, _ *mcp.CallToolRequest, in input) (*mcp.CallToolResult, output, error) {
	sum := sha256.Sum256([]byte(in.Text))
	return nil, output{SHA256: hex.EncodeToString(sum[:])}, nil
}

func main() {
	server := mcp.NewServer(&mcp.Implementation{Name: "langbraid-go-tools", Version: "0.0.0"}, nil)
	mcp.AddTool(server, &mcp.Tool{
		Name:        "sha256",
		Description: "Returns the SHA-256 hash of a text, in hex.",
		// Only a claim. LangBraid ignores it unless the application gives the tool a rating.
		Annotations: &mcp.ToolAnnotations{ReadOnlyHint: true},
	}, hash)
	if err := server.Run(context.Background(), &mcp.StdioTransport{}); err != nil {
		log.Fatal(err)
	}
}
