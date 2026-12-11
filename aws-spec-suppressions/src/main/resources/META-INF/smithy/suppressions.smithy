$version: "2"

metadata suppressions = [
    // Smithy4s loads the published AWS specs on their own, before any of this repo's models, and fails on one
    // DANGER event: CloudWatch has two errors with the ResourceNotFound code. It also prints one build warning per
    // style event, thousands for EC2's enums. None concerns the operations this repo generates clients for.
    { id: "QueryErrorCode", namespace: "com.amazonaws.cloudwatch", reason: "Known ambiguity in the published spec" }
    { id: "EnumShape", namespace: "com.amazonaws.cloudwatch", reason: "Published enum names are not upper snake case" }
    { id: "EnumShape", namespace: "com.amazonaws.ec2", reason: "Published enum names are not upper snake case" }
    { id: "DeprecatedTrait", namespace: "com.amazonaws.cloudwatch", reason: "Published spec" }
    { id: "DeprecatedTrait", namespace: "com.amazonaws.ec2", reason: "Published spec" }
    { id: "PatternTrait", namespace: "com.amazonaws.cloudwatch", reason: "Published spec" }
    { id: "OperationInputOutputName", namespace: "com.amazonaws.ec2", reason: "Published spec" }
    { id: "PaginatedTrait", namespace: "com.amazonaws.ec2", reason: "Published spec" }
]
