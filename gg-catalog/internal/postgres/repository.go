package postgres

import (
	"context"
	"fmt"

	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/diegox-acf/gg-catalog/internal/catalog"
)

type Repository struct {
	pool *pgxpool.Pool
}

func NewRepository(pool *pgxpool.Pool) *Repository {
	return &Repository{pool: pool}
}

func (r *Repository) ListProducts(ctx context.Context, filter catalog.ListProductsFilter) ([]*catalog.Product, string, error) {
	rows, err := r.pool.Query(ctx, queryListProducts,
		filter.CategoryID,
		filter.PageToken,
		filter.PageSize+1, // fetch one extra to detect next page
	)
	if err != nil {
		return nil, "", fmt.Errorf("list products: %w", err)
	}
	defer rows.Close()

	var products []*catalog.Product
	for rows.Next() {
		p := &catalog.Product{}
		if err := rows.Scan(
			&p.ID, &p.SKU, &p.Slug, &p.Name, &p.Brand, &p.Description,
			&p.CategoryID, &p.PriceCents, &p.Currency, &p.Specs,
			&p.StockStatus, &p.CreatedAt, &p.UpdatedAt,
			&p.ImageURL, // raw image key; service rewrites to a public URL
		); err != nil {
			return nil, "", fmt.Errorf("list products scan: %w", err)
		}
		products = append(products, p)
	}
	if err := rows.Err(); err != nil {
		return nil, "", fmt.Errorf("list products rows: %w", err)
	}

	var nextToken string
	if int32(len(products)) > filter.PageSize {
		products = products[:filter.PageSize]
		// The next page starts after the last product returned, not after the extra one.
		nextToken = fmt.Sprintf("%d", products[len(products)-1].ID)
	}

	return products, nextToken, nil
}

func (r *Repository) GetProduct(ctx context.Context, id int64) (*catalog.Product, error) {
	p := &catalog.Product{}
	err := r.pool.QueryRow(ctx, queryGetProduct, id).Scan(
		&p.ID, &p.SKU, &p.Slug, &p.Name, &p.Brand, &p.Description,
		&p.CategoryID, &p.PriceCents, &p.Currency, &p.Specs,
		&p.StockStatus, &p.CreatedAt, &p.UpdatedAt,
		&p.ImageURL, // raw image key; service rewrites to a public URL
	)
	if err != nil {
		return nil, fmt.Errorf("get product %d: %w", id, err)
	}
	return p, nil
}

func (r *Repository) GetProductBySlug(ctx context.Context, slug string) (*catalog.Product, error) {
	p := &catalog.Product{}
	err := r.pool.QueryRow(ctx, queryGetProductBySlug, slug).Scan(
		&p.ID, &p.SKU, &p.Slug, &p.Name, &p.Brand, &p.Description,
		&p.CategoryID, &p.PriceCents, &p.Currency, &p.Specs,
		&p.StockStatus, &p.CreatedAt, &p.UpdatedAt,
		&p.ImageURL, // raw image key; service rewrites to a public URL
	)
	if err != nil {
		return nil, fmt.Errorf("get product slug %q: %w", slug, err)
	}
	return p, nil
}

func (r *Repository) GetProductsByIDs(ctx context.Context, ids []int64) ([]*catalog.Product, error) {
	rows, err := r.pool.Query(ctx, queryGetProductsByIDs, ids)
	if err != nil {
		return nil, fmt.Errorf("get products by ids: %w", err)
	}
	defer rows.Close()

	var products []*catalog.Product
	for rows.Next() {
		p := &catalog.Product{}
		if err := rows.Scan(
			&p.ID, &p.SKU, &p.Slug, &p.Name, &p.Brand, &p.Description,
			&p.CategoryID, &p.PriceCents, &p.Currency, &p.Specs,
			&p.StockStatus, &p.CreatedAt, &p.UpdatedAt,
			&p.ImageURL, // raw image key; service rewrites to a public URL
		); err != nil {
			return nil, fmt.Errorf("get products by ids scan: %w", err)
		}
		products = append(products, p)
	}
	return products, rows.Err()
}

func (r *Repository) CreateProduct(ctx context.Context, actor catalog.Actor, in catalog.ProductWrite) (*catalog.Product, error) {
	var p *catalog.Product
	err := pgx.BeginFunc(ctx, r.pool, func(tx pgx.Tx) error {
		var err error
		p, err = scanProductWrite(tx.QueryRow(ctx, queryInsertProduct,
			in.SKU, in.Slug, in.Name, in.Brand, in.Description, in.CategoryID,
			in.PriceCents, in.Currency, string(in.Specs), in.StockStatus,
		))
		if err != nil {
			return err
		}
		return recordAudit(ctx, tx, actor, catalog.AuditProductCreated, p.ID, p.Name,
			map[string]any{"product": catalog.ProductFields(p)})
	})
	if err != nil {
		return nil, fmt.Errorf("create product: %w", err)
	}
	return p, nil
}

func (r *Repository) UpdateProduct(ctx context.Context, actor catalog.Actor, id int64, in catalog.ProductWrite) (*catalog.Product, error) {
	var p *catalog.Product
	err := pgx.BeginFunc(ctx, r.pool, func(tx pgx.Tx) error {
		// Locked, so the old values recorded are the ones this update replaces.
		before, err := scanProductWrite(tx.QueryRow(ctx, queryLockProduct, id))
		if err != nil {
			return err
		}
		p, err = scanProductWrite(tx.QueryRow(ctx, queryUpdateProduct,
			id, in.SKU, in.Slug, in.Name, in.Brand, in.Description, in.CategoryID,
			in.PriceCents, in.Currency, string(in.Specs), in.StockStatus,
		))
		if err != nil {
			return err
		}
		changes := catalog.ProductChanges(before, p)
		if len(changes) == 0 {
			return nil
		}
		return recordAudit(ctx, tx, actor, catalog.AuditProductUpdated, p.ID, p.Name,
			map[string]any{"changes": changes})
	})
	if err != nil {
		return nil, fmt.Errorf("update product %d: %w", id, err)
	}
	return p, nil
}

func (r *Repository) DeleteProduct(ctx context.Context, actor catalog.Actor, id int64) error {
	err := pgx.BeginFunc(ctx, r.pool, func(tx pgx.Tx) error {
		p, err := scanProductWrite(tx.QueryRow(ctx, queryDeleteProduct, id))
		if err != nil {
			return err
		}
		return recordAudit(ctx, tx, actor, catalog.AuditProductDeleted, p.ID, p.Name,
			map[string]any{"product": catalog.ProductFields(p)})
	})
	if err != nil {
		return fmt.Errorf("delete product %d: %w", id, err)
	}
	return nil
}

// scanProductWrite scans productWriteCols.
func scanProductWrite(row pgx.Row) (*catalog.Product, error) {
	p := &catalog.Product{}
	if err := row.Scan(
		&p.ID, &p.SKU, &p.Slug, &p.Name, &p.Brand, &p.Description,
		&p.CategoryID, &p.PriceCents, &p.Currency, &p.Specs, &p.StockStatus,
		&p.CreatedAt, &p.UpdatedAt,
	); err != nil {
		return nil, err
	}
	return p, nil
}

func (r *Repository) ListCategories(ctx context.Context) ([]*catalog.Category, error) {
	rows, err := r.pool.Query(ctx, queryListCategories)
	if err != nil {
		return nil, fmt.Errorf("list categories: %w", err)
	}
	defer rows.Close()

	var categories []*catalog.Category
	for rows.Next() {
		c := &catalog.Category{}
		if err := rows.Scan(&c.ID, &c.Slug, &c.Label, &c.Icon, &c.CreatedAt); err != nil {
			return nil, fmt.Errorf("list categories scan: %w", err)
		}
		categories = append(categories, c)
	}
	return categories, rows.Err()
}

func (r *Repository) SaveImage(ctx context.Context, actor catalog.Actor, img *catalog.ProductImage) (*catalog.ProductImage, error) {
	out := &catalog.ProductImage{}
	err := pgx.BeginFunc(ctx, r.pool, func(tx pgx.Tx) error {
		if err := tx.QueryRow(ctx, querySaveImage, img.ProductID, img.Key).Scan(
			&out.ID, &out.ProductID, &out.Key, &out.Position, &out.CreatedAt,
		); err != nil {
			return err
		}
		return recordImageAudit(ctx, tx, actor, catalog.AuditImageUploaded, out)
	})
	if err != nil {
		return nil, fmt.Errorf("save image: %w", err)
	}
	return out, nil
}

func (r *Repository) ListImages(ctx context.Context, productID int64) ([]*catalog.ProductImage, error) {
	rows, err := r.pool.Query(ctx, queryListImages, productID)
	if err != nil {
		return nil, fmt.Errorf("list images: %w", err)
	}
	defer rows.Close()

	var imgs []*catalog.ProductImage
	for rows.Next() {
		img := &catalog.ProductImage{}
		if err := rows.Scan(&img.ID, &img.ProductID, &img.Key, &img.Position, &img.CreatedAt); err != nil {
			return nil, fmt.Errorf("list images scan: %w", err)
		}
		imgs = append(imgs, img)
	}
	return imgs, rows.Err()
}

func (r *Repository) DeleteImage(ctx context.Context, actor catalog.Actor, id int64) (string, bool, error) {
	var inUse bool
	img := &catalog.ProductImage{ID: id}
	err := pgx.BeginFunc(ctx, r.pool, func(tx pgx.Tx) error {
		if err := tx.QueryRow(ctx, queryDeleteImage, id).Scan(&img.ProductID, &img.Key); err != nil {
			return err
		}
		if err := tx.QueryRow(ctx, queryImageKeyInUse, img.Key).Scan(&inUse); err != nil {
			return fmt.Errorf("check image key: %w", err)
		}
		return recordImageAudit(ctx, tx, actor, catalog.AuditImageDeleted, img)
	})
	if err != nil {
		return "", false, fmt.Errorf("delete image %d: %w", id, err)
	}
	return img.Key, inUse, nil
}

// recordImageAudit files an image change under its product, so it shows in the product's history.
func recordImageAudit(ctx context.Context, tx pgx.Tx, actor catalog.Actor, action string, img *catalog.ProductImage) error {
	var name string
	if err := tx.QueryRow(ctx, queryProductName, img.ProductID).Scan(&name); err != nil {
		return fmt.Errorf("get product %d name: %w", img.ProductID, err)
	}
	return recordAudit(ctx, tx, actor, action, img.ProductID, name,
		map[string]any{"image_id": img.ID, "image_key": img.Key})
}
