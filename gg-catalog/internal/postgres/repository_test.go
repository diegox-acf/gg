package postgres

import (
	"context"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"github.com/diegox-acf/gg-catalog/internal/catalog"
)

// One container serves every case. The paging cases read the seeded products.
func TestRepository(t *testing.T) {
	repo, pool := setupRepo(t)
	ctx := context.Background()

	t.Run("paging returns every product once, in order", func(t *testing.T) {
		var want []int64
		rows, err := pool.Query(ctx, `SELECT id FROM products ORDER BY id`)
		require.NoError(t, err)
		for rows.Next() {
			var id int64
			require.NoError(t, rows.Scan(&id))
			want = append(want, id)
		}
		require.NoError(t, rows.Err())
		require.Greater(t, len(want), 100, "the seed must fill several pages")

		var got []int64
		token := ""
		for page := 0; page <= len(want); page++ {
			products, next, err := repo.ListProducts(ctx, catalog.ListProductsFilter{PageSize: 50, PageToken: token})
			require.NoError(t, err)
			for _, p := range products {
				got = append(got, p.ID)
			}
			if token = next; token == "" {
				break
			}
		}
		assert.Equal(t, want, got)
	})

	t.Run("a page that ends on the last product has no next page", func(t *testing.T) {
		var total int32
		require.NoError(t, pool.QueryRow(ctx, `SELECT count(*) FROM products`).Scan(&total))

		products, next, err := repo.ListProducts(ctx, catalog.ListProductsFilter{PageSize: total})
		require.NoError(t, err)
		assert.Len(t, products, int(total))
		assert.Empty(t, next)
	})

	t.Run("deleting an image says whether other products still use its file", func(t *testing.T) {
		var ids []int64
		for _, sku := range []string{"IMG-1", "IMG-2"} {
			p, err := repo.CreateProduct(ctx, admin, newProduct(sku))
			require.NoError(t, err)
			img, err := repo.SaveImage(ctx, admin, &catalog.ProductImage{ProductID: p.ID, Key: "shared-test.webp"})
			require.NoError(t, err)
			ids = append(ids, img.ID)
		}

		key, inUse, err := repo.DeleteImage(ctx, admin, ids[0])
		require.NoError(t, err)
		assert.Equal(t, "shared-test.webp", key)
		assert.True(t, inUse, "the second product still shows it")

		_, inUse, err = repo.DeleteImage(ctx, admin, ids[1])
		require.NoError(t, err)
		assert.False(t, inUse, "nobody uses it any more")
	})
}
