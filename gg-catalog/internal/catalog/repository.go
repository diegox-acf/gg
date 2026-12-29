package catalog

import "context"

// Repository is the port that the domain layer requires from any persistence adapter.
// The postgres package provides the primary implementation.
type Repository interface {
	ListProducts(ctx context.Context, filter ListProductsFilter) ([]*Product, string, error)
	GetProduct(ctx context.Context, id int64) (*Product, error)
	GetProductBySlug(ctx context.Context, slug string) (*Product, error)
	GetProductsByIDs(ctx context.Context, ids []int64) ([]*Product, error)
	ListCategories(ctx context.Context) ([]*Category, error)

	// Admin writes. Each records an audit entry for the actor in the same transaction
	// (ADR-024), except an update that changes nothing. CreateProduct returns the new row;
	// the others return pgx.ErrNoRows when the id does not exist.
	CreateProduct(ctx context.Context, actor Actor, in ProductWrite) (*Product, error)
	UpdateProduct(ctx context.Context, actor Actor, id int64, in ProductWrite) (*Product, error)
	DeleteProduct(ctx context.Context, actor Actor, id int64) error
	SaveImage(ctx context.Context, actor Actor, img *ProductImage) (*ProductImage, error)
	// DeleteImage also reports whether another image row still uses the same file.
	DeleteImage(ctx context.Context, actor Actor, id int64) (key string, inUse bool, err error)

	ListImages(ctx context.Context, productID int64) ([]*ProductImage, error)
	ListAudit(ctx context.Context, filter AuditFilter) (*AuditPage, error)
}
