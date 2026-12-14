package ai.csap.apidoc.boot.autoconfigure.hiddene2e;

import ai.csap.apidoc.annotation.ApiModel;
import ai.csap.apidoc.annotation.ApiModelProperty;
import lombok.Data;

/**
 * 运行时只校验带 {@code @ApiModel} 的请求体。
 */
@Data
@ApiModel(value = "请求")
public class HiddenReq {
    @ApiModelProperty(value = "名称")
    private String name;
}
